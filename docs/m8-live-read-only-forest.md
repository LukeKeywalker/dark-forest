# M8 Live Read-Only Forest — operator runbook

Use this runbook to operate a private mirror of an authorized Agent Canvas
tree. See the [M8 verification notes](milestones/m8-live-read-only-forest.md)
for the tested scope and preview status. All values below are placeholders.

## 1. What this is

A **live read-only forest mirror**: the M8 Mirror feed
(`tools/m8/feed/`, library `tools.m8.feed`) performs ONE bounded,
authorized Canvas API **GET-only metadata poll per invocation** over an
explicit rewrite-root conversation tree and delivers conversation
lifecycle metadata (ids, parent edges, archived flag, mapped execution
state, exact workspace) to a private read-only forest server through
HTTPS ingest. The feed reads **conversation metadata only** — never
messages, events, transcripts, tool payloads or evidence content — and
never routes, edits or redirects the existing observer
(`darkforest/observers/`).

The serving side is the production-shaped private runtime
(`darkforest.server.PrivateMain`, `DF_PRIVATE_MODE=readonly`).

## 2. Hard prohibitions (feed + serving)

- No message/event/transcript/content reads; metadata only.
- Do NOT route the existing observer through this path; it is untouched.
- Never print or log secrets, conversation IDs, raw fetched data, or
  exception text that can carry paths/internals. CLI output is exit codes
  plus at most one closed error code on stderr.
- Do not store operational data as evidence; evidence about this
  milestone must be anonymized (see §8).
- No demo surfaces, no cutover of any existing deployment.
- The existing compose/stack in this repository is **not an approval and
  not a deploy recipe**; deployment authorization is separate and
  explicit.

## 3. Server-side decisions (private runtime)

| Decision | Value / rule |
|---|---|
| Entry point | `darkforest.server.PrivateMain`, `DF_PRIVATE_MODE=readonly` (lane-D landed mode; `shadow` remains the fail-closed default) |
| Env surface | EXACTLY `{DF_PRIVATE_MODE, DF_PRIVATE_ORIGIN, DF_PRIVATE_WORKSPACE, DF_PRIVATE_CANVAS_ORIGIN}`; the last two ONLY in `readonly`; any other `DF_*` key refuses startup (closed, names/values never echoed) |
| `DF_PRIVATE_ORIGIN` | exact private HTTPS authority (strict grammar, no trimming) |
| `DF_PRIVATE_WORKSPACE` | absolute, exact working directory; no whitespace, no `.`/`..` segments |
| `DF_PRIVATE_CANVAS_ORIGIN` | DISTINCT trusted HTTPS Canvas authority (same strict grammar as origin) |
| Database | **SEPARATE private DB only** — the M8 mirror store. **No V10; uses V1–V9.** No seed data. |
| Forest/workspace registration | register forest `main`, workspace `mirror` |
| Grants | `membership_grants` Read-only for workspace `mirror`, granted ONLY to an externally verified individual actor. **The private individual setup — actor verification and grant issuance — is EXTERNAL to this milestone** and must be completed before any session is honored. |
| Identity | gateway `private_auth.sessions` **SELECT only** — digest, expiry, revocation filter; **per-frame gateway session revalidation AND mirror Read revalidation** are active (lane-D readonly guards): every outbound frame and every mirror read re-checks the same actor's unexpired, unrevoked session; errors fail closed; missing identity fails closed (anonymous refused); no issuer, no mock, no picker |
| DB secret | `/run/secrets/pg_app_password` mounted read-only, NOFOLLOW, role-UID readable (0400/0440) |
| Ingest secret | **separate strong `ingest_token`** bearer at `/run/secrets/ingest_token`; the producer authenticates through the bounded constant-time Bearer gate ONLY (cookies are never an ingest credential); absent token ⇒ 401, absent hook ⇒ retryable 503 |
| Mutations | every user mutation (claims/releases/…) refused at the store boundary with ZERO durable effect; no workers, no leases |
| Demo | no demo APIs, no demo routes, no `DF_DEMO_MODE` |

## 4. Mirror feed operation

One invocation = one poll + one drain (`tools/m8/feed/cli.py`):

```
python3 -m tools.m8.feed.cli \
  --mirror <absolute-private-sqlite-path> \
  --root <rewrite-root-conversation-uuid> \
  --workspace <exact-absolute-working-dir> \
  --canvas-origin <trusted-https-canvas-origin> \
  --canvas-key-file <private-canvas-key-file> \
  --ingest-url <https-mirror-ingest-url> \
  --ingest-key-file <private-ingest-key-file>
```

- All inputs are explicit arguments; nothing is discovered from the
  environment. `:memory:` is an audit-library mode only — the CLI
  refuses it; an operator run always persists to a private file.
- Canvas access is GET-only (`/api/conversations/<uuid>`,
  `missing_ok`); delivery is a direct HTTPS POST — no redirects, no
  proxies, no payload printing.
- The feed keeps its own **independent private SQLite** cursor/queue
  (0700 owned directory, private single-link file, read-only schema
  precheck before any write; unrelated databases are rejected, never
  modified): events + snapshots + cursor commit in ONE transaction;
  **HTTP 204 is PINNED** — pending rows are deleted only after a 204;
  restart replays pending rows byte-identically.
- Exit codes: `0` complete poll + delivery; `3` incomplete poll (some
  branch unresolved — nothing was guessed, nothing reconciled); `1`
  fail-closed refusal (one closed code on stderr).
- Traversal pins: depth 64, 4096 conversations (hard PG cap; any source
  sample stays separate), batches ≤ 100; cycles, overflow, exact-id/edge
  violations and root-guard violations (`forestroot == root UUID`,
  `parent == null`, exact workspace) fail closed. Full contract:
  `tools/m8/feed/contract.md`.

## 5. Setup sequence (operator, conceptual — no live values)

1. Provision the SEPARATE private mirror DB (no V10; uses V1–V9; no
   seed); register forest `main` and workspace `mirror`.
2. Complete the EXTERNAL private individual setup first: verify the
   individual actor through the external gateway and insert the Read-only
   `mirror` membership grant for that actor only.
3. Mount `/run/secrets/pg_app_password` and a separately generated strong
   `/run/secrets/ingest_token` (read-only, NOFOLLOW, owner-UID 0400/0440).
4. Start the private runtime in `readonly` mode with the exact env
   surface above; verify the startup refusal behavior for any stray
   `DF_*` key before continuing.
5. Verify the gateway session table is reachable SELECT-only
   (digest/expiry/revocation) and that anonymous access fails closed;
   per-frame gateway and mirror Read revalidation are expected to cut
   revoked/expired sessions.
6. Run ONE feed invocation against the explicit root/workspace; confirm
   exit code 0 and that pending rows drained. Repeat on the operator's
   chosen interval — one poll per invocation, never a resident daemon
   owned by this milestone.
7. Keep the existing observer and existing deployment untouched; this
   milestone has no cutover.

## 6. Safe rollback (no production effects)

In order; each step is independently safe:

1. **Stop only the new poll** — cease feed invocations. The mirror feed
   is additive; stopping it changes nothing else.
2. **Remove M8 read grants and sessions** — revoke the Read-only
   `mirror` membership grant and any gateway session rows created for
   the M8 actor.
3. **Isolate the mirror** — stop the private `readonly` runtime and
   archive/quarantine the private mirror DB and the feed's private
   SQLite state. They hold no production data path.
4. Confirm the existing deployment (observer, original server, original
   DB) is untouched — this milestone never wrote to any production
   surface. No data migration, no cutover step exists, so none is
   needed.

## 7. Refusal and recovery

The feed fails closed with a closed code vocabulary (full list in
`tools/m8/feed/contract.md`): storage/privacy refusals
(`not_private`, `unrelated_schema`, `storage`, `config_mismatch`),
authorization refusals (`root_missing`, `root_not_forestroot`,
`root_parent_unexpected`, `workspace_mismatch`, `edge_mismatch`,
`bad_metadata`), bound refusals (`cycle`, `depth`, `overflow`), and
delivery refusals (`delivery_unconfirmed`, `bad_send_result`).

Recovery: fix the named condition (path permissions, tree shape,
delivery endpoint), then re-run. Pending events survive any refusal —
nothing is dropped or acked without 204. An incomplete poll (exit 3)
reconciles nothing; re-poll until the tree resolves. A corrupt cursor
file refuses to resume by design — the operator either repairs the
private file or starts a fresh one (the old one can be isolated; it
contains metadata only).

## 8. Evidence and limitations (anonymized)

Acceptable evidence about this milestone is limited to: closed exit
codes, closed error codes, bounded counters from the feed report
(created/updated/archived/recovered/hidden/excluded/incomplete_fetches/
pending_after), and static file paths. Never acceptable: conversation
IDs, workspace paths, Canvas origin values, token/key material, fetched
records, or any message/event content. Operational data produced by live
runs is NOT evidence and must not be stored as such or exposed.

Honest limitations (also in `tools/m8/feed/contract.md`): diamond
listings fail closed; delisting reconciliation is delayed while any
branch is incomplete; strict time advance is per-node only; single-owner
assumption per mirror state file (no flock); `:memory:` is audit-library
only (the CLI refuses it); `send` is interpreted as returning an HTTP
status with **204 pinned** (coordinate with the mirror endpoint before
integration).

## 9. Tests

Run the isolated fixture from the repository root on the configured Linux
build host with the [browser test prerequisites](../README.md#browser-and-reload-tests)
installed. The runner serializes sbt, creates a disposable PostgreSQL
instance and uses synthetic conversations and a temporary session.

```bash
M8_AUDIT=fixture bash tools/engine/m4-slot.sh \
  "M8-parity-fixture-$(date -u +%Y%m%d%H%M%S)" --pg \
  browser/fullLinkJS server/compile
```

The fixture runs the feed tests, isolation check and private browser
checks. A separate authorized source comparison is limited to bounded
ancestry and direct children. Neither test requires a live user session.

## 10. Ownership

- `docs/m8-live-read-only-forest.md` — this runbook.
- `tools/m8/feed/` — Mirror library, CLI, tests, contract.
- Everything else in `tools/m8/`, `server/`, `wire/`, `core/` and the
  existing observer stack is owned by its own lanes and was NOT edited
  by this milestone's docs pass.
