# DarkForest M5 — Abacus private stack: operator runbook and rollback — J10 MEASURED (E6 130/130) + J11/J12 post-verification docs clarification

> **PRE-CUTOVER NOTICE — [M6-PARITY-20261225], 2026-12-25 (docs-only notice;
> added by M6 worker D; NO runbook content below is changed).** Milestone 6 —
> pre-cutover UI parity ([docs/milestones/m6.md](../docs/milestones/m6.md)) —
> is now a requirement ahead of any future cutover decision. This supersedes
> the M5 "chain ends here; NO successor" terminal decision **only**. Everything
> else stands: M5 remains **BLOCKED / NOT ACCEPTED**; Agent Canvas enforcement
> remains **REQUIRED (CLOSED, not waived) and BLOCKED**; deployment remains
> **NO-GO** (§8 item 3/11 and §9); and **M6 grants no live approval, no route,
> no traffic, no smoke and no production access**. There is no M7.

> **STATUS: LANDED at `abacus/rollback.md` (J8 corrections + J10 MEASURED).**
> **J10 MEASURED (exclusive slot):** `bash abacus/stack/rehearse.sh e6-r2` →
> **130/130 checks PASS** (113 + 17 demo-surface negatives; aggregation guard
> `checks == EXPECTED_CHECKS == 130` enforced), run
> `e6-r2-20261224-092542-89299-eeb52ef4` (2026-12-24T09:25:43Z →
> 09:26:08Z), E6 image `sha256:54c2b01f…25314` (slug `e6-r2`, SUCCESS,
> untagged — coordinator-verified 73 exact context objects / stable
> manifest of 406 inputs per build), teardown verified + synthetic secrets disposed + postlude
> verified. **Isolated release checkpoint F13→F14→F15 COMPLETE**
> (`m5-release-20261224T102318Z-606696`, 10:23:18→11:14:33 UTC, rc0; five
> validators; migration/rollback 32/32 + 143/143 runtime checks) — isolated
> release only; deployment NO-GO (§8 item 11). **E5/J5 history retained as
> HISTORICAL ONLY:** J5 r3 113/113 (E5=D4 source) + r1/r2 measured failures
> preserved. K2/L3 landed after J5 and BEFORE E6/J10; the affected gates were
> later revalidated in the isolated F13–15 chain — still NOT deployment and
> NOT genuine Agent Canvas. The J11/J12 documentation clarifications are
> after-the-fact and post-release-freeze; they are NOT themselves tested
> inputs. D4 runtime corrections LANDED
> (`server/m5-private.md` header, suite 43 checks). All drafts preserved
> untouched at `target/verification/m5-J{,7,8}-draft*/` +
> `target/verification/m5-J-draft{1,2,3}/`. Scope authority:
> [docs/dark-forest-rewrite.md](../docs/dark-forest-rewrite.md) §7, [docs/dark-forest-e2e.md](../docs/dark-forest-e2e.md),
> [docs/milestones/m4.md](../docs/milestones/m4.md) FINAL handoff, the **LANDED D3 runtime
> contract** (`server/m5-private.md` — `darkforest.server.PrivateMain`) and the
> **LANDED E4 image contract** (`abacus/image.md` — `image.json` schema
> `darkforest-m5-image/3`).
>
> **STANDING: shadow-only default. NO traffic. NO live approval exists anywhere in
> M5. Nothing in this runbook authorizes operational activation.** NO live smoke is
> part of M5. Authenticated HTTPS/WSS live traffic is **EXPLICITLY OUT OF SCOPE /
> NOT RUN** (not a counted PASS or SKIP). The M5 migration importer is
> **synthetic-only** — nothing in this runbook suggests operational reuse. NO `sudo`
> appears in any procedure or example.

## 1. Components and contracts

| Piece | Owner | Contract | Identity rule |
|---|---|---|---|
| Private image builder | E | **LANDED** `abacus/image.md` + `abacus/image/` | `image.json` schema `darkforest-m5-image/3`, status SUCCESS, `tagged:false`; immutable `sha256:<64hex>` `image_id`; **no mutable tag ever**. Final-build evidence: `m5-image-e6-r2` (immutable untagged image `sha256:54c2b01fb6c3a8289635505c0cd5542b55fc7b8f3aee9a4b60b944026ab25314`, SUCCESS; coordinator-verified 73 exact context objects / stable manifest of 406 inputs per build). `m5-image-e5-r2` (image `sha256:e0bcfdcb…cc682b`) is **HISTORICAL ONLY** (J5-era; kept for reference) |
| Private runtime | D | **LANDED D3 + D4 corrections** `server/m5-private.md` | `darkforest.server.PrivateMain`; D4 session-expiry fix + atomic gateway verification + cookie strictness + secrets hardening (suite 43 checks); env EXACTLY `{DF_PRIVATE_MODE?, DF_PRIVATE_ORIGIN}` (any other `DF_*` key refuses startup, closed); secrets `/run/secrets/pg_app_password` (+ `ingest_token` serve-only); ENTRYPOINT pinned vector `["/opt/java/bin/java","-XX:ActiveProcessorCount=2","-Xmx1536m","-XX:-UsePerfData","-cp","/app/jars/*","darkforest.server.PrivateMain"]` |
| Private stack template | J | **LANDED** `abacus/stack/compose.yaml` | Dedicated compose project; app + PG16 only; digest-pinned; bounded, least-privilege |
| Rehearsal | J | **LANDED** `abacus/stack/rehearse.sh` | Unique fresh unpredictable project; per-run nonce labels; full-64-hex ownership proofs; evidence `target/verification/m5-stack-<id>/summary.txt` |

Stack invariants (compose template, rewrite §7; D3 §10; E4 §4):

- **Explicit project** (`name: darkforest-private`); **exactly two services** — the app
  and private PostgreSQL 16. No other service; no monitoring DB reuse; **no inference
  nginx route or existing Compose project is touched**.
- App image referenced **only** by immutable id (`DF_APP_IMAGE_ID`); DB image pinned
  `postgres@sha256:e7642ac3e515e24afb33f63eb6a21f3326e4c0ae6110129f5ef206ee48502c93`
  (local id `sha256:f67ed0fd71923a18e1e67a6a1a3592056b3b85616fdff9c8dc17ef2ea0ebc729`,
  PG 16.16) — **guard via `RepoDigests` (NOT `RepoTags`)**. `pull_policy: never`
  everywhere; invocations use `--pull never --no-build`: **nothing is pulled or built**.
- **Local daemon pins (rehearsal enforces EXACTLY):** Docker server **27.3.1**,
  compose **2.29.7**, context `default` on `unix:///var/run/docker.sock`.
- **Loopback-only origin**: the app publishes `127.0.0.1` only; **PG publishes no
  port** — dedicated bridge network; `db:5432` reachable only from the app inside it.
  (`internal: true` can break loopback app publication — version-dependent,
  unverified — so a dedicated bridge is kept; the isolation guarantee that matters:
  no host binding on the db, exactly two attachments, app loopback-only.)
- **No GPU, no Docker socket, no watch/hot-swap/debug**, no shell in the app image
  (FROM scratch); probes are external HTTP only.
- Bounds: app 2.0 CPU / 2048m / 512 PIDs / tmpfs `/tmp` 64m (E4
  `compose_bounds_expected_by_j`, JVM `-Xmx1536m`/`ActiveProcessorCount=2`); db 1.0 /
  1024m / 256 PIDs; bounded tmpfs; json-file logs capped (10m × 2, checked via
  `.HostConfig.LogConfig.Config`); read-only rootfs; no-new-privileges; **cap_drop
  ALL on BOTH, NO capability re-added** (db entrypoint runs as uid/gid 70 — image
  fact; non-root path verified by reading the pinned entrypoint in draft1).
- **Persistent data is a fail-closed dedicated bind**, NOT an automatic named volume:
  `DF_PG_DATA_PATH` must be a dedicated, externally-provisioned, quota-constrained,
  empty, non-symlink directory owned uid/gid 70 mode 0700 (§4.1). Long-syntax bind;
  NOTE (J5): compose v2.29.7 does NOT support `create_host_path` (validator
  rejects it) and the Docker daemon auto-creates missing bind sources (compose
  models `bind.create_host_path=true`) — so the §4.1 preflight MUST verify the
  path EXISTS before `up` (unset variables still refuse via `${...:?}`); no
  automatic named volumes anywhere. The rehearsal `!override`-replaces this bind
  with a bounded 512m uid-70 tmpfs; no external volume is created or removed.
- **Secret mounts (D3 §1.1 — regular files, read-only, NO symlinks, O_NOFOLLOW at
  read; app UID 10001):** two-file split keeps the APP mount at strict 0400/uid-10001
  while the db bootstrap (uid 70) reads its own file:
  - `pg_app_password` — APP ONLY → `/run/secrets/pg_app_password`; deployment owner
    uid 10001, mode 0400.
  - `pg_app_password_bootstrap` — DB ONLY, retargeted to `/run/secrets/pg_app_password`;
    SAME value (provisioning duplicates it out-of-band); deployment owner uid 70,
    mode 0400.
  - `pg_admin_password` — DB ONLY (entrypoint); deployment owner uid 70, mode 0400.
  - `ingest_token` (serve only) — APP ONLY; owner uid 10001, mode 0400.
  - Exact content contract: **64 lowercase hex chars + ONE trailing LF (65 bytes)** —
    the bootstrap enforces the shape strictly (no embedded LF/CR ever).
  - **Rehearsal deviation (documented, non-root):** the rehearsal creates these files
    mode 0444 inside a 0700 private evidence dir (the unprivileged rehearsal user
    cannot chown to uid 10001/70; the 0700 dir is the host-peer guard; values are
    synthetic and ephemeral). **J4: the rehearsal performs NO `cp` of a secret
    EVER** — the override redirects `pg_app_password_bootstrap.file` at the SAME
    single private ephemeral `pg_app_password` file (exactly two regular unshared
    files, both unlinked after verified teardown); the separate paths above remain
    the DEPLOYMENT provisioning contract.
- **No credentials/config values on argv, in files, on stdout or in logs — only
  references.** App container env is EXACTLY `{DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN}`;
  any other `DF_*` key refuses startup (D3 §1, closed refusal). The rehearsal
  performs NO inspect/config/env/log reads — not even redirected; only precise
  allowlisted nonsecret `--format` fields.
- **DDL bootstrap security model (J3 — CRITICAL):** the app role `darkforest_app` is
  **NOT the database owner** and holds **NO CREATE on the database** (a db-owner
  could self-provision a fake `private_auth` schema and bypass the external gateway).
  The `darkforest` database stays owned by the entrypoint superuser (`postgres`);
  `darkforest_app` gets **CONNECT only** on the database and **owns schema `public`**
  with USAGE+CREATE inside it (the migration surface V1..V9) — and nothing beyond.
  Fixed flags: `LOGIN NOSUPERUSER NOCREATEDB NOCREATEROLE NOREPLICATION NOBYPASSRLS`
  (PG16 has no `NOSYSADMIN` — draft1/2 error removed), bounded connections. Password
  set via psql **`\password` stdio** (secret streamed by `cat` into psql stdin —
  never argv/SQL-text/variables/files/logs); server logging OFF first in the session
  (`log_statement='none'`, `log_min_error_statement='panic'`,
  `log_min_duration_statement=-1`); psql stdout/stderr to `/dev/null` (nothing
  recorded, success or failure). The rehearsal verifies: `datdba == postgres`,
  `has_database_privilege('darkforest_app','darkforest','CREATE') == false`, no
  `private_auth`/`auth` schema, exact role flags.
- **Two-gate db healthcheck:** `pg_isready -U postgres -d darkforest` over TCP
  127.0.0.1 (init temp server is socket-only — no interval race) AND exact role
  semantics. The app `depends_on` the db with `condition: service_healthy` (J5)
  so it never races the init phase (run-2 evidence: a parallel app crashed on
  the socket-only temp server).

## 2. Exact build and isolated-check procedure (future, authorized slots only)

```sh
# 1) Build the immutable image (E; exclusive build/test slot; FOREGROUND):
bash abacus/image/build.sh FRESH_SLUG
#    -> target/verification/m5-image-FRESH_SLUG/image.json (schema /3, SUCCESS only)

# 2) Isolated stack rehearsal (J; same exclusive slot; FOREGROUND):
bash abacus/stack/rehearse.sh FRESH_SLUG
#    -> target/verification/m5-stack-<id>/summary.txt (private, closed values only)
```

Final-build evidence: `target/verification/m5-image-e6-r2/image.json`
(schema `/3`, status SUCCESS, `tagged:false`, immutable untagged image
`sha256:54c2b01fb6c3a8289635505c0cd5542b55fc7b8f3aee9a4b60b944026ab25314`;
coordinator-verified 73 exact context objects / stable manifest of 406 inputs
per build). E5
(`m5-image-e5-r2`, image `sha256:e0bcfdcb…cc682b`) is **HISTORICAL ONLY**
(J5-era; failed attempts r1/r2 and the r3 113/113 measurement preserved as
evidence). The MEASURED isolated revalidation was `bash
abacus/stack/rehearse.sh e6-r2` (J10 exclusive slot; FOREGROUND; no external
timeout) — **130/130 isolated revalidation, NOT deployment authorization**.
Nothing else in this runbook authorizes execution.

Rehearsal guards (J4): sanitized inherited environment (any `DOCKER_*`/`COMPOSE_*`/
`BUILDKIT_*`/`BUILDX_*`/`DF_*` NAME rejected; values never read; the guard runs
FIRST so the script's own names are never rejected); compose version pin
2.29.7 (a single literal leading `v` is stripped — J5; the pin itself exact);
`umask 077`; each evidence
mkdir fresh with `|| die` (race-safe); checkout symlink-free INCLUDING parent
dirs; read-only preflight mirroring the E4 build exactly — pin
`project/build.properties` (inode 2936910, size 18, sha256 `5c151cfd…`), tracking
files `pg.run`/`pg.env`/`e2e.lock` absent (incl. symlinks), pg-lifecycle status
`not running` — and the SAME checks re-run fresh in the exit postlude (state
never touched); EXACT daemon/compose version pins + default unix context;
`image.json` schema/3 + SUCCESS + tagged:false guards (typed jq — `// empty` never
trusts boolean false); pinned ENTRYPOINT vector; PG `RepoDigests` guard; NO
unformatted `docker image inspect` anywhere; `--no-trunc` full-64-hex ownership
proofs with an INDEPENDENT verified id list as the ONLY teardown authority
(immutable `.Image` ids — never `.Config.Image` refs; one per service incl.
stopped; captured vars are never authority; network ≤ 1 with labels and
membership a subset of the just-verified ids; `network ls` failure fails closed;
project volume absent pre and post);
**ALL `docker compose` calls via the fixed `env -i` allowlisted array** (absolute
docker, `--env-file /dev/null`, explicit project/project-directory/files; no config
overrides, no implicit `.env`, no profiles, no external timeout — an external
timeout cannot invoke a shell function); `up -d --wait --wait-timeout 300` (internal
bound; no timed `up` leaving resources behind; compose up/down/restart output
SUPPRESSED — no raw docker stdout/stderr ever shown; on up failure, nonce-guarded
narrow diagnostics are captured before teardown); **ownership + ALL resource
bounds proven BEFORE any curl/psql/restart** (any failed proof check is FATAL
before restart; closed diagnostics: state status/exitcode/restarts/health — NO
private logs); observed port from `.NetworkSettings.Ports` (host port 0 ⇒
HostConfig shows 0); `.HostConfig.Tmpfs` ALL entries/sizes both services;
`.HostConfig.LogConfig.Config` both; runtime `.Mounts` with **RW=false required
for every secret + bootstrap bind** (tmpfs entries in `.Mounts` optional —
`HostConfig.Tmpfs` is authoritative; unexpected entries forbidden); db ports:
`{"5432/tcp": null}` (PG16 EXPOSE, unpublished) allowed, real bindings forbidden;
HTTP refusal matrix (hardened `curl -q --noproxy '*'`, no `-L`; disposable
in-process WS handshake nonce — never hardcoded, never echoed); readiness bounded
by ELAPSED time with response status only; SQL via explicit
`psql -X -q -U postgres -d darkforest` (internal `statement_timeout`; psql stderr
suppressed); bounded app-only restart after ownership re-proof with **port
re-derivation + loopback-only re-validation BEFORE any post-restart curl** (the
docker-assigned port can change on restart); single-attempt fail-closed scoped
teardown (`down --timeout 30`, NO `--volumes`, NO `--remove-orphans`; absence
verified with rc); **fixed independent inventory (missing ≠ pass); PASS finalized
only AFTER verified teardown AND the fresh pin/tracking/pg-idle postlude AND the
exactly-once completion flag AND a verified summary write — a fatal can never
finalize PASS**; summary nonzero on any unverified state. It never reads logs/env,
never does broad docker cleanup, and performs **no live smoke**.

The authenticated browser window is **deliberately not rehearsed and is recorded as
OUT OF SCOPE / NOT RUN** (not a counted PASS or SKIP): no session issuer exists;
sessions resolve ONLY from the externally provisioned gateway-owned
`private_auth.sessions` table (D3 §3.1), which does not exist yet; every
authenticated surface answers **401 closed**. Fabricating a session is not safe.
See §5 and §8/§9.

## 3. What the rehearsal does NOT do

No live smoke; no production data; no real secrets (ephemeral synthetic fixtures
generated in-process under the private evidence dir only — never `/tmp` outside the
repo — disposed by unlink of the TWO specifically-known files after verified
teardown; NO `cp` of a secret ever — the override redirects the bootstrap secret
at the same single file); no PG host port; no pull/build; no inference route change; no shared
network/profile/volume reuse; no log/env/inspect-blob reads (not even redirected);
no worker, Canvas call or Plant path exists in the runtime at all (D3 §2/§7); no
`sudo`; no container creation/inspection beyond allowlisted narrow `--format` reads;
no authenticated HTTPS/WSS live traffic (OUT OF SCOPE / NOT RUN).

**Teardown-failure policy (J6 — no recurrence):** any teardown failure (nonzero
`down` rc, unexpected residual container/network/volume, or unverified absence)
MUST **STOP the run immediately and request review** — even when the resource
counts are already zero. Do NOT proceed to secret disposal or finalisation after
a failed teardown (J5 r1 recurrence guard: r1 continued past a failed `down`
rc; the correct behaviour is STOP + review). Deferred synthetic-fixture
disposal after a stopped run is performed ONLY as a separate, explicitly scoped
closeout: exact default-local-context confirmation, re-proved rc=0 zero counts
for the run's project AND nonce filters (containers incl. stopped, networks,
volumes), exact parent chain owned/0700/symlink-free, the exact known file names
only, regular single-link user-owned files, no other entries — then scoped
`unlink` + empty `rmdir` (metadata only — never read or display secret
contents; prior failure evidence is never erased).

## 4. Authorized future deployment — preflight template (limits, ports, backups, quota)

Deployment happens ONLY under separate authorization (§9) and ONLY after ALL of:

1. **Persistent data path precondition (external; fail-closed; NO automatic volume;
   NO sudo):** `DF_PG_DATA_PATH` must be a DEDICATED directory on a filesystem with
   an ENFORCED HARD SIZE QUOTA for that path. Verify with the host's own tooling in
   your authorized context — e.g. `findmnt -no FSTYPE,TARGET -T <path>` then
   `xfs_quota -x -c 'state' <mount>` (or `repquota`, per filesystem) — and provision
   a **hard cap** (template value: 10 GiB, with headroom per rewrite §7). The
   directory must be EMPTY at first init (the entrypoint skips init — and the DDL
   bootstrap — on a non-empty data dir), owned uid/gid 70, mode 0700, NOT a symlink.
   NOTE (J5): compose v2.29.7 does not support `create_host_path` and the daemon
   auto-creates missing bind sources — so this preflight IS the fail-closed
   control: a missing/unverified path MUST be refused BEFORE `up` (an unset
   variable still refuses via the template's `${DF_PG_DATA_PATH:?...}`).
   Deployment FAILS CLOSED if unverified. The rehearsal never relies on this
   (bounded 512m tmpfs instead).
2. **Disk headroom:** confirm free space under the data-root and evidence dirs
   (rehearsal guard threshold: ≥ 1 GiB; deployment: confirm per rewrite §7).
3. **Port availability:** the loopback app port must be verified free immediately
   before `up` (nothing else binds `127.0.0.1:<port>`); the template takes the port
   from `DF_APP_PORT` (rehearsal uses docker-assigned `0`; the OBSERVED binding is
   then read from `.NetworkSettings.Ports`, never from `.HostConfig.PortBindings`).
4. **Secrets provisioning (external, private; D3 §1.1):** a deployment-owned 0700
   directory holding regular files (NEVER symlinks), provisioned in the operator's
   authorized context (no sudo in this runbook):
   - `pg_app_password` — owner uid **10001**, mode **0400** (app read path).
   - `pg_app_password_bootstrap` — owner uid **70**, mode **0400** (db bootstrap;
     SAME value — provisioning duplicates it out-of-band, e.g. generate once then
     copy with the proper owners; never via shell variables/logs).
   - `pg_admin_password` — owner uid **70**, mode **0400** (entrypoint).
   - `ingest_token` (serve only) — owner uid **10001**, mode **0400**.
   Exact content for `pg_app_password` (+ bootstrap copy): **64 lowercase hex chars
   + one trailing LF (65 bytes)** — the bootstrap enforces this shape strictly (no
   embedded LF/CR ever; `\password` stdio only). Rotate on schedule; **values never
   enter the repo, argv, configs or logs** — only `DF_SECRET_DIR` references them.
   This stack never prints them.
5. **Backups:** before any cutover write, take a verified backup of the staging PG
   (`pg_dump -Fc` via pipe-only, per the M4 P5 restore pattern) and keep the legacy
   route's drain procedure ready (§7). Confirm restore drills remain green.
6. **Gateway authorization:** the private HTTPS/WSS entry point (§5) must exist and
   be authorized; until then the runtime is unreachable-by-design (fail closed).
7. **Resource headroom:** CPU/memory headroom for the bounded limits above on the
   dedicated host; no GPU is reserved or needed (WebGL is client-side).

Deployment invocation (template; run from a clean shell — any inherited
`DOCKER_*`/`COMPOSE_*`/`BUILDKIT_*` variable can override compose behavior and must
be absent; the template's fail-closed `${...:?}` interpolations refuse unset inputs):

```sh
export DF_APP_IMAGE_ID=sha256:<from image.json>   # immutable id, never a tag
export DF_APP_PORT=<preflight-checked free port>
export DF_PG_DATA_PATH=<dedicated externally-provisioned quota-constrained empty dir>
export DF_SECRET_DIR=<private dir, 0700, regular files per §4.4>
export DF_PRIVATE_ORIGIN=https://<authorized private authority>
export DF_PRIVATE_MODE=shadow                      # shadow-only default; serve requires separate authorization
docker compose -p darkforest-private -f abacus/stack/compose.yaml up -d --pull never --no-build
```

Readiness: `GET http://127.0.0.1:<port>/dark-forest/live` and
`.../dark-forest/ready` (network-internal, closed statuses; 503 until PG reachable
AND migrations EXACTLY V1–V9 recorded — D3 §6). No smoke on the live route is part
of M5; `./verify smoke --target abacus` remains a **separately authorized** future
gate (docs/dark-forest-e2e.md).

## 5. Private sign-in gateway and the session bridge (IdP DEFERRED — decision 1)

- The private HTTPS/WSS entry point must: terminate TLS; **forward the original
  `Host` and browser `Origin` unchanged**; **inject NO forwarded headers** —
  `Forwarded`, `X-Forwarded-For`, `X-Forwarded-Host`, `X-Forwarded-Proto` are
  rejected BY PRESENCE, value-independent (D3 §4 — a gateway that rewrites or adds
  them fails closed with 403, never a silent bypass); duplicate `Host`/`Origin`
  headers are rejected (closed 422, D3 §4 — D3-spec territory, not
  curl-rehearsed); keep host publishing loopback-only.
- **Individual sign-in — IdP DEFERRED** (`docs/milestones/m5-demo-creator.md`
  [M5-DEMO-CREATOR-20261224-0859] decision 1; rewrite §7 superseded). An
  isolated mock demo only: a per-tab `sessionStorage` "Demo account" picker
  (Laminar dropdown, predefined names/roles; switching clears/disposes the view,
  commands and subscriptions, then reloads/rebinds); server-recognized
  predefined identities/grants — **no client role/actor trust anywhere**. The
  demo tab picker is **NOT authentication**. **Private deployment stays
  fail-closed with NO picker fallback.** The runtime verifies EXISTING sessions
  only; it has **no issuer**, no test-session table, no test-session route, no
  login page, no diagnostic bypass, no seed identities, and never trusts spoofed
  actors or identity headers.
- **Session bridge status: STILL OPEN.** Per D3 §3.1, sessions resolve ONLY from the
  externally provisioned, schema-qualified **`private_auth.sessions`** table —
  provisioned and OWNED by the external gateway/IdP; the app role holds at most
  SELECT-only; token digests only (SHA-256 lowercase hex of the UTF-8 raw token,
  `SessionTokens.sha256Hex` encoding), never raw tokens; the runtime never creates
  or writes the table — and per J3 the app role cannot even create schemas
  (no CREATE on the database; not the db owner). Until such sessions exist, every
  authenticated surface answers **401 closed** and the runtime serves no private
  data — deliberate fail-closed behavior. Workspace grants remain the actual current
  PG `membership_grants` rows, re-read on welcome/revalidation (D3 §3).
- WebSocket upgrade requires `Origin` exactly `https://<Host>`; message sizes/rates
  bounded; access revocation cancels queued content and purges caches (D3 §4,
  rewrite §4).

## 6. Cutover sequence (future, authorized; rewrite §7 "Switch and recover")

1. **Shadow first:** deploy with `DF_PRIVATE_MODE=shadow` — read-only fence: every
   mutation refused with zero durable effect; ingest answers retryable 503; no
   worker exists. Shadow a copy of the input with external actions disabled.
2. **Freeze the queue:** quiesce legacy writers; allow producers to queue (their
   retry/quarantine contract keeps events durable).
3. **Final consistent import:** apply the last import via the authorized B-importer
   path (**synthetic-only in M5 — NO operational reuse is suggested or authorized**)
   and verify parity (fixed-clock counts, sampled histories, badges, tree order,
   hidden-record visibility — A/B contracts).
4. **Switch together:** activate ingest routing and browser routing **simultaneously**
   (one maintenance window; no half-switched state), resume queued events with
   deduplication (source-event uniqueness inside a forest), and activate **one**
   worker. (**The D3 private runtime runs NO worker in ANY mode** — worker
   activation is a post-M5, separately authorized decision.)
5. **Post-switch signals** (bounded, redacted — no prompts, event bodies or
   credentials in logs; rewrite §7): liveness/readiness; journal lag (commit head vs
   projection cursor); claim conflicts (revision conflicts, receipts); request
   latency (window/claim budgets); outbox age. A journal gap or stale base triggers
   resnapshot (rewrite §4), never silent divergence.
6. **Inference routes:** the inference nginx routes and existing Compose projects
   are **left alone** — no change is part of this stack or any M5 action.

## 7. Rollback (rewrite §7 "Switch and recover"; pre- vs post-write)

- **Before new writes:** rollback restores the OLD route and drains queued input.
  PostgreSQL staging is discarded; nothing durable was created by the new stack.
- **After new writes:** **PostgreSQL is authoritative.** Roll back to a compatible
  Scala image (same migrations, same claims) OR enter read-only recovery; then
  reconcile the change journal and remote effects (Canvas lookups by reserved UUID —
  never re-mint an id; reconcile ambiguous outcomes before retry).
- **Never restore the stale SQLite backup** after new writes: it would lose claims
  (explicit-release-only policy; no leases/auto-release) and could duplicate Canvas
  operations (rewrite §7; M4 P5 restore evidence pattern). **Stale SQLite after
  writes is forbidden.**
- Claims survive restarts and deployments until explicit release (rewrite §3);
  rollback must preserve owner badges and claim revisions — verified by the
  claim-race/claim-lifetime/stale-owner cases (docs/dark-forest-e2e.md).
- Rollback of the stack itself: stop ONLY the dedicated project's containers
  (`docker compose -p darkforest-private ... down` — scoped; the rehearsal teardown
  is fail-closed and owned-only: full-64-hex ids + nonce labels verified before a
  single scoped `down`, absence verified after with rc, foreign resources never
  touched); the persistent data path (quota-backed dedicated directory) is RETAINED
  for forensics; disposal is a separate, authorized, verified step — never broad
  docker cleanup, never blind `down --volumes`.

## 8. Readiness blockers and runbook reality (explicit; NO claims of live capabilities)

1. **The M5 migration tooling is synthetic-only.** The legacy fixture (A), importer
   (B) and rehearsal probes (C) operate on synthetic SQLite/PG data with frozen
   clocks. **NO operational reuse of any M5 importer/fixture is suggested or
   authorized.** No real DarkForest data has been imported, compared or migrated
   anywhere.
2. **The D3 private runtime runs NO workers** (no `CreationWorker`/`M4Worker`, no
   Canvas adapter — D3 §2/§7). Worker activation is a post-M5, separately
   authorized decision.
3. **Any live sign-in, smoke, production or external action requires SEPARATE
   authorization AND private enforcement.** There is **NO proxy/gateway
   substitute** for the MANDATORY true Agent Canvas native ownership
   enforcement using the SAME authoritative claim (A7
   [M5-CANVAS-OWNER-20261224-0901] — CLOSED, REQUIRED, **BLOCKED** pending the
   genuine-source evidence set; §9): a claim-aware write gateway is NOT an
   acceptable alternative. A gateway + individual-IdP integration is
   ADDITIONALLY required for any deployment (§5); the demo picker is NOT
   authentication. Nothing in M5 grants it; the chain ends at M5; no live
   approval is in force; deployment is **NO-GO**.
4. **Stale SQLite after writes is forbidden** (§7) — PostgreSQL is authoritative
   after new writes.
5. **D4, E5/E6 and J artifacts:** the runtime and image builder are LANDED.
   The FINAL build is **E6** — `m5-image-e6-r2`, immutable untagged image
   `sha256:54c2b01f…25314` (SUCCESS, `tagged:false`; coordinator-verified);
   D4 corrections landed with the runtime suite at 43 checks, including the
   session-expiry fix; this stack/bootstrap/rehearsal/runbook is LANDED (J4
   targeted static fixes + J5/J8 updates). **E5/J5 are HISTORICAL ONLY**
   (failed attempts kept): J5 ran the first authorized isolated rehearsal —
   run `e5-r2-20261224-080538-3409505-e2f34c64` (2026-12-24T08:05:39Z →
   08:06:04Z) measured **113/113 checks PASS** on the E5=D4 image source;
   failures r1 (compose config validation) and r2 (bootstrap/healthcheck) are
   preserved as measured failure evidence. The **J10 isolated revalidation**
   on E6 (`e6-r2`, run `e6-r2-20261224-092542-89299-eeb52ef4`) measured
   **130/130 PASS** — isolated revalidation only, **NOT deployment**. Per
   `docs/milestones/m5-demo-creator.md` §5, ALL previously recorded green
   results — including these — are **historical only, NOT acceptance**.
   **K2 and L3 LANDED after J5 and BEFORE E6/J10** (K2 creator-claim **184/184**
   `m4-M5-K2-r1` 08:16:02–08:18:35 UTC; L3 demo+private **77/77**
   `m4-M5-L3-r1` 08:39:05–08:40:26 UTC — 34 demo + 43 private); E6 is the
   final build after K2/L3, and the affected gates were later revalidated in
   the isolated F13–15 chain — still NOT deployment and NOT genuine Agent
   Canvas.
   **J8 CORRECTIONS LANDED** (draft preserved at `target/verification/
   m5-J8-draft1/`; J7 preserved; SHAs in the draft MANIFESTs): build-agnostic
   rehearsal status (the executable
   identifies the ACTUAL immutable image from the requested slug's
   `image.json` — no hardcoded build result) + **17 ADDITIVE demo-surface
   negative checks** (expected full count 113+17=**130**, enforced by the
   J8 aggregation guard — a MISSING check is never a pass; measured ONLY by
   the first authorized E6 run, NO premature acceptance): private
   404-all-methods on every `/dark-forest/demo*` path (exact drained
   404 bodies compared IN MEMORY as 0/1 — raw bodies never logged/echoed),
   synthetic exchange POST refused identically (no binding, NO Set-Cookie,
   no `dfdemo-`/`df_session`/Bearer leak; leak scans print ONLY booleans),
   demo WS path 404 (no upgrade, no subprotocol echo), host gate BEFORE
   routing (403 closed kind on demo paths), private index 401 with NO
   picker marker/label, post-probe strict counts (1/1/1/0). Probe statuses
   are CLOSED (curl's real rc decides; transport failure/timeout/oversize
   fail closed; capture capped at 64 KiB; strict 3-digit parsing). ALL 113
   landed checks, lifecycle bounds and protections remain INTACT. **J10
   MEASURED (exclusive slot):** `bash abacus/stack/rehearse.sh e6-r2` →
   **130/130 checks PASS** (113 + 17 demo negatives; aggregation guard
   `checks == EXPECTED_CHECKS == 130` enforced), run
   `e6-r2-20261224-092542-89299-eeb52ef4` (2026-12-24T09:25:43Z →
   09:26:08Z), E6 image `sha256:54c2b01f…25314` (slug `e6-r2`, SUCCESS,
   untagged), teardown verified + synthetic secrets disposed + postlude
   verified. **Truthful limits:** authenticated HTTPS/WSS live OUT OF SCOPE /
   NOT RUN; deployment-only paths unexercised (persistent quota bind + §4.1
   preflight, `ingest_token` serve-only, gateway/IdP provisioning); this is
   a rehearsal revalidation against E6, NOT a full-release acceptance (the
   addendum §5 gates were later revalidated in the isolated F13–15 chain —
   still NOT deployment or genuine Agent Canvas; E5 history retained —
   J5 r3 113/113, r1/r2 measured failures preserved).
6. **J5 confirmed facts (first authorized run — r3 PASSED 113/113):**
   CONFIRMED in J5 (compose v2.29.7, local config-resolution checks): `!override`
   IS supported (replace semantics for sequences; additive mappings incl. the
   top-level `secrets:` redirect merge); long-syntax `create_host_path` is NOT
   supported (validator rejects it — removed from the template; the daemon
   auto-creates missing bind sources, so §4.1 preflight is the fail-closed
   control). Run-2 findings (fixed in J5): the bootstrap must PIPE the SQL
   heredoc + secret pair into psql's stdin (the J3 /dev/null edit had dropped
   the psql invocation — role never created; pipe restored with ON_ERROR_STOP +
   PGHOST cleared + --no-password --no-psqlrc); the app waits for the db
   healthcheck via `depends_on: service_healthy` (no init race). CONFIRMED at
   runtime (r3): `up --wait --wait-timeout 300`; `.HostConfig.Tmpfs` fidelity;
   `.Mounts[].RW` (RW=false required for every secret+bootstrap bind — passed);
   network-inspect membership ids full-form; `\password` non-tty stdin (role
   created; app authenticated; V1–V9 migrations ran); tmpfs `uid=/gid=`;
   db entrypoint non-root path (healthy as uid 70); `env -i` PATH/HOME
   allowlist sufficiency; `docker network ls --no-trunc`; PG16
   `{"5432/tcp": null}` unpublish shape; pg-lifecycle `status` string
   (`not running`). Port stability across `restart`: the docker-assigned port
   CHANGED (33132 → 33133) and the J4 re-derivation + loopback re-validation
   handled it — the fix is load-bearing. J10 (E6) confirmed: all 17
   demo-surface negatives PASS on E6 (demo-prefix 404-drain, host-gate-
   before-routing, index 401 no-marker, strict counts 1/1/1/0); the
   aggregation guard works; restart port re-derivation load-bearing again
   (33144 → 33145). REMAINING UNVERIFIED (deployment-only
   paths, not exercised by the rehearsal): persistent quota bind + §4.1
   preflight; `ingest_token` serve-only mount; gateway/IdP provisioning.
7. **App env exactness is not runtime-inspected** (no inspect/env blobs): it is
   guaranteed by the template plus the D3 startup refusal of any other `DF_*` key.
8. **No gateway/IdP exists.** Until then nobody can authenticate; the runtime is
   401-closed and unreachable by design.
9. **No live smoke has been run.** `./verify smoke --target abacus` requires
   separate authorization and does not exist in M5 scope.
10. **Performance figures are NOT certified** (M4 FINAL: load figures are
    SQL-loader rates, not HTTP throughput; no GPU/display proof; browser RSS
    unmeasured).
11. **Isolated release checkpoint (F13→F14→F15) — COMPLETE (isolated release
    only):** the whole-checkpoint chain
    `target/verification/m5-release-20261224T102318Z-606696/` (2026-12-24T
    10:23:18Z → 11:14:33 UTC, rc0) ran all FIVE suites in the order
    laws → e2e → reload → scale → migration; each suite ran once in this chain
    and was independently validated on completion, all five validations
    repeated at finalization, across F13→F14→F15;
    migration/rollback gates: **32/32** and **143/143** runtime checks.
    **This is an isolated release checkpoint — SEPARATE from:** actual Agent
    Canvas ownership enforcement (MANDATORY per A7, CLOSED, **BLOCKED**
    pending the genuine-source evidence set — §9), gateway/individual-IdP
    integration (DEFERRED — §5; the demo picker is NOT authentication), live
    smoke (**NOT RUN**), and deployment (**NO-GO**; separate authorization
    required). Final status ledger:
    [docs/milestones/m5.md](../docs/milestones/m5.md). **J11 note:** this
    documentation clarification is after-the-fact and post-release-freeze; it
    is NOT itself a tested input (the tested executable state is unchanged:
    rehearsal `abf6001d…` post-J10 comments-only; run-tested J9 state
    `2d0ebc98…`/`8211fb50…`; the tested runbook snapshot is preserved at
    `target/verification/m5-J11-20261224T111848Z/rollback-tested.md`,
    hash-identical to `3b6d1c90…`).
12. **Demo surface vs. private gateway (J7; decision 1 + A7 posture):**
    - **E5 HISTORICAL vs K2+L3 CHANGED:** the J5 r3 113/113 measurement
      predates BOTH landed surfaces — K2 (decision 2 creator-claim:
      confirmed creation atomically initialised owner = original requester at
      revision 1, ONE audit 0→1 + journal, no interim unclaimed, no synthetic
      claim receipt, no pending/failed/import retroactive change, no replay
      reclamation, no worker attribution) and L3 (decision 1 demo: Laminar
      per-tab picker, binding exchange + demo WS, with the L3 fixes — RAW
      subprotocol resolve key, inactive-surface drain discipline, `putHeaders`
      `no-store`/`nosniff` preserving Content-Type). The E5 image contains
      NEITHER; E6 (K2+L3) was the revalidation target and WAS exercised by
      the J10 stack rehearsal (130/130). That run is SEPARATE from the
      isolated F13–15 release chain — the stack rehearsal was NOT rerun by
      ./verify release. Still NOT deployment and NOT genuine Agent Canvas.
      The rehearsal executable is build-agnostic (identifies the actual image
      per slug) and the demo negatives run against whatever image the slug
      names.
      **E5 scope correction (J8):** NO evidence exists — and none may be
      claimed — that a pre-demo E5 generic response proved the same demo
      behavior: pre-demo code had NO demo-prefix route (the L1/L3
      demo-prefix 404-drain hardening did not exist), so `/dark-forest/demo*`
      fell through to the asset branch => unauthenticated **401** (a
      DIFFERENT behavior; J5 r3 ran no demo-path checks at all). The demo
      negatives validate the **E6** contract exclusively. No raw-body
      diagnostics anywhere; in-repo owner work referenced only.
    - **The demo picker is NOT authentication** and has **NO Canvas
      integration / performs NO Canvas action** (`server/m5-demo.md` §6).
      **Real Agent Canvas ownership enforcement is MANDATORY (A7 CLOSED) and
      BLOCKED (required, not waived):** no writable isolated Agent Canvas
      source exists in this workspace, no verified user binding / direct-path
      evidence; the **N** workstream is read-only inspection/specification;
      fixtures and mock tests do NOT count (§9).
    - **Private auth remains DEFERRED / fail-closed:** the private runtime
      never serves the demo API (every `/dark-forest/demo*` path 404s for
      every method; no picker fallback) — the J7 negatives prove exactly
      this. **No live authorization exists**; no live smoke; the M5 chain
      ends here.

## 9. Rollout decisions — SUPERSEDED by the 2026-12-24 decision addendum

The previously open defaults are RESOLVED by `docs/milestones/m5-demo-creator.md`
([M5-DEMO-CREATOR-20261224-0859] decisions 1–2, retained by
[M5-CANVAS-OWNER-20261224-0901]) and by the A7 targeted edits to
`docs/dark-forest-rewrite.md` (§3 creation default + enforcement limit; §7 open
decisions). The old unclaimed/IdP/direct-Canvas defaults are explicitly
superseded here; everything else in this runbook is unchanged:

- **Identity provider — DEFERRED (decision 1).** Isolated mock demo only: the
  per-tab `sessionStorage` "Demo account" picker (predefined names/roles;
  switching clears/disposes then reloads/rebinds); server-recognized
  identities/grants; NO client role/actor trust anywhere. **The demo tab picker
  is NOT authentication.** **Private deployment stays fail-closed with NO
  picker fallback** (§5).
- **Creator claim — RESOLVED (decision 2): auto-claim, revision 1.** The first
  visible **confirmed** new Dark Forest conversation is ALWAYS exclusively
  claimed by the original requesting actor — including retries, reconciliation
  and delayed completion, regardless of worker. No claims on pending/failed.
  Claims are **held until explicit owner release, even across restart**; **no
  reclaim after release by replay**. **No retroactive changes** to
  preexisting/imported state or normal rules. **AUTHORIZED reads intact**
  (teammates with read can view; nonowner writes denied). Atomic
  projection/journal & revision; audit once.
- **Owner handoff policy** for a departing claim owner — still UNRESOLVED;
  safe default remains explicit handoff (decision 2's explicit-release
  semantics govern claim lifetime, not transfer to another owner).
- **Direct Canvas ownership enforcement — CLOSED/REQUIRED (A7), BLOCKED
  (required, not waived).** Ownership MUST ALSO be enforced INSIDE Agent Canvas
  itself using the SAME authoritative claim: server-side normal permissions AND
  the current individual owner for direct API/transport writes, message
  sends/edits, interrupt/resume, queued jobs/retries; non-owner Canvas UI
  read-only; authorized teammate viewing intact; individual server-resolved
  actor — no shared service credential, no client-provided label; race-safe
  fencing through execution; recheck grants/session and claim revision incl.
  release/reclaim; no stale sessions/replays; explicit release only; no
  operational change. **BLOCKED:** there is **no writable isolated Agent Canvas
  source** (the workspace holds only Dark Forest host clients and server
  adapters/test doubles) and **no verified user binding / direct-path
  evidence**; the dedicated **N** workstream is a read-only
  inspection/specification reference — **fixtures and mock tests do NOT count**.
  Required to unblock: isolated genuine Agent Canvas source + sanctioned user
  mapping + cross-product direct-path integration + two-user direct
  write/view/denial/revocation/session/race/retry evidence.
- **Separate deployment authorization** — REQUIRED for any live action; nothing in
  this runbook grants it. The chain ends at M5; no live approval is in force.

## 10. File inventory (LANDED) and integration points

| Landed path | Kind |
|---|---|
| `abacus/stack/compose.yaml` | LANDED — dedicated digest-pinned private stack template (J4) |
| `abacus/stack/pg/055-darkforest-bootstrap.sh` | LANDED — one-shot non-superuser DDL bootstrap (strict hex+LF shape; app NOT db owner; `\password` stdio; logging-off-first; psql pipe RESTORED in J5 with ON_ERROR_STOP + PGHOST cleared + --no-password --no-psqlrc; `/dev/null` streams) |
| `abacus/stack/rehearse.sh` | LANDED — isolated foreground rehearsal (J4: independent verified-id teardown authority; env -i fixed array; proof-before-curl; completion-flag + postlude verdict). J8 corrections LANDED; **J10 MEASURED on E6: 130/130 PASS** (run `e6-r2-20261224-092542-89299-eeb52ef4`) |
| `abacus/rollback.md` | LANDED — this runbook. J8 corrections LANDED; J10 MEASURED; J11 docs clarification (status/§8 items 3/5/11/§10) |
| `target/verification/m5-J{7,8}-draft1/` | DRAFT EVIDENCE (preserved) — J7 targeted edits + J8 corrections (J8 content landed); originals SHA-pinned in each MANIFEST.md for drift check |
| `MANIFEST.md` | draft freeze manifests at `target/verification/m5-J{,7}-draft*/` (evidence; preserved untouched) |

Integration points: E4's `image.json` (schema `/3`, `image_id`, pinned ENTRYPOINT
vector, `compose_bounds_expected_by_j`) is the ONLY app image identity; D3's
`PrivateMain` fixes env surface, secret paths/mount contract (§1.1), probes, route
table and the `private_auth.sessions` resolver contract (this template feeds exactly
those); the gateway/IdP integration (§5) and data import (B/H paths, synthetic-only
in M5) remain the open fronts listed in §8/§9.
