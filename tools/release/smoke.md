# tools/release/smoke.md — M5 restricted live-smoke safety contract (worker F; LANDED under F3)

> **Status: LANDED under F3 (2026-12-24); deny-default contract. NOTHING here
> has been executed; no live approval exists anywhere in M5 and NO live probe
> has run. Owned paths: NEW `tools/release/smoke` (executable, DEFAULT
> BLOCKED), this file. Consumed read-only: docs/dark-forest-e2e.md ("Abacus
> smoke"), docs/dark-forest-rewrite.md
> §7 ("Abacus only" / "Switch and recover"), docs/milestones/m4.md FINAL handoff
> ("Smoke only if separately authorized"), docs/milestones/m5.md (no live
> approval in force).**

## 1. Scope and authority

`./verify smoke --target abacus` is the ONLY smoke entry point and is
**STRICTLY separately authorized**. It is:

* **never** invoked by `./verify release` (the release runner runs exactly
  laws, e2e, reload, scale, migration — and refuses any argument that could
  reach smoke);
* **never** runnable against any target other than the exact approved target
  `abacus` (any other argument exits 2);
* **never** enable-able through an environment variable (a set
  `DF_SMOKE_*`/`SMOKE_*`/`DF_TARGET`/`DF_RELEASE_TARGET` variable is refused by
  name; values are never read);
* **fail-closed by default**: the in-repo verb exits 1 (BLOCKED) until an
  approved operational authorization exists. It has **no exit-0 path** — there
  is no fake pass.

## 2. Preconditions (ALL required; none may be guessed or fabricated in-repo)

1. **Approved operational authorization** — a separate approval artifact
   provisioned OUTSIDE this repository by the authorized operator (identity
   provider decision, private route, deployment window, named operator). No
   path to it is guessed by any script; its existence and scope are confirmed
   by the coordinator/operator, not by this checkout.
2. **Provisioned private route + IdP** — the approved private HTTPS/WSS entry
   point and individual sign-in (rewrite §7: loopback-bound origin, individual
   sign-in). Hostnames, ports and credentials are NEVER stored in-repo, NEVER
   guessed, and NEVER printed.
3. **Externally provisioned read-only runner** — the live probes themselves run
   OUTSIDE this checkout under that authorization, using a runner provided by
   the operator (not by this repository). The in-repo verb performs NO network
   action whatsoever, now or under authorization.

## 3. Required authenticated read-only live checks (the authorized procedure)

From docs/dark-forest-e2e.md ("Abacus smoke") — read-only against the approved
private route using a **synthetic workspace** only:

| # | Check | Read-only observation |
|---|---|---|
| s1 | private HTTPS route | the approved private route answers the health/readiness endpoint (status + latency only) |
| s2 | authenticated WSS upgrade | an individually authenticated session upgrades `/dark-forest/stream` over WSS (handshake metadata only) |
| s3 | readiness | the application reports ready (liveness + migration + database readiness; no internals) |
| s4 | bounded window | one subscription returns a bounded first window (counts/bytes only — no event bodies) |
| s5 | existing synthetic history | one pre-seeded synthetic history reads back consistently (ids/counts only) |
| s6 | reconnect | one deliberate reconnect succeeds with fresh authorization (metadata only) |

Every check is READ-ONLY. No mutation, no production data, no shared
inference workload, no Compose project other than the approved one is touched.
The runner STOPS on the first failure.

## 4. Abort evidence (required on any failure or abort)

Recorded, bounded and REDACTED (timestamp, route identity as approved, HTTP/WSS
status, image revision/digest, bounded diagnostics — never prompts, event
bodies, credentials, tokens, headers or env values):

* UTC timestamp of the abort;
* the approved route identity (as authorized; never a guessed hostname);
* the status code / close code of the failing check;
* the deployed image revision (digest pin);
* bounded redacted diagnostics (closed codes / counts only);
* an explicit statement that production data, services and shared inference
  workloads were untouched.

Evidence lands in the operator-provisioned location outside this repository
(the in-repo verb writes nothing).

## 5. What this contract forbids (hard limits)

* No guessed hostname, port, path, credential or token — ever.
* No environment-variable enable/redirect of smoke — ever.
* No network action from this checkout — ever (the authorized probes live in
  the externally provisioned runner).
* No fake pass: an exit 0 from the in-repo verb is unreachable; an authorized
  implementation is a SEPARATE reviewed change (coordinator decision +
  operational approval artifact), never a flag or env flip.
* No invocation from `./verify release`, from any gate helper, or from any
  script other than an explicit operator invocation of `./verify smoke
  --target abacus` under a live authorization.
* No production data access; synthetic workspace only.

## 6. Current status

**BLOCKED.** No approval artifact, no provisioned route/IdP, no externally
provisioned runner exists. The M5 chain ends at M5; smoke remains blocked
until the coordinator records a separate authorization. This file and
`tools/release/smoke` are the frozen contract any future authorized run must
satisfy.
