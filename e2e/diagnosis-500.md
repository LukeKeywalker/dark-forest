# Diagnosis — HTTP 500 on `POST /dark-forest/test-session` ([M1-D-500])

**Author:** executor D (e2e; Canvas `cbe0a680-ad87-5570-b942-6e2f9d328599`). **Date:** 2026-12-22.
**Status:** ROOT CAUSE FOUND + empirically reproduced. **Fix:** WIRED BY EXECUTOR C — verified in
source 2026-12-22 (`SessionStore.scala` binds `java.sql.Timestamp` at the JDBC boundary, exactly
the shape recommended in §3; the helper comment cites this document). **D's e2e regression
verification** (run `./verify e2e` past the first synthetic login) is PENDING the coordinator's
build-slot handoff. **Server fix was required:** YES. **Harness correction required:** NO — the
harness request is correct; one diagnostic-only harness improvement was applied (bounded response
body in the login error, §5).

---

## 1. Root cause

`darkforest.server.JdbcSessionStore` binds raw `java.time.Instant` values to JDBC parameters via
`PreparedStatement.setObject(int, Object)`:

- `server/src/main/scala/darkforest/server/SessionStore.scala:168` — the shared `update` helper
  (`statement.setObject(index + 1, value)`); `issue()` feeds it `now`/`expiresAt` (`Instant`) for
  the purge `DELETE ... WHERE expires_at < ?` and the `INSERT ... (created_at, expires_at)`.
- `SessionStore.scala:143` — `resolve`: `statement.setObject(2, Instant.now())`.
- `SessionStore.scala:157` — `liveCount`: `statement.setObject(1, Instant.now())`.

The pinned pgjdbc **42.7.7** `PgPreparedStatement.setObject(int, Object)` has **no
`java.time.Instant` branch** — its constant pool references `java/time/LocalDate`, `LocalTime`,
`OffsetTime`, `LocalDateTime`, `OffsetDateTime`, but not `Instant` — so the call falls through to:

```
org.postgresql.util.PSQLException: Can't infer the SQL type to use for an instance of
java.time.Instant. Use setObject() with an explicit Types value to specify the type to use.
```

`JdbcPool.inTransaction` rolls back and **re-raises** (`IO.raiseError`), http4s `HttpApp` has no
error handler for it → **HTTP 500, empty body**. Every other failure in the `testSession` route
has an explicit code (403 origin / 429 rate-limit / 415 content-type / 413 body / 400 actor), so
`deps.sessions.issue` is the *only* path to a 500 — matching the recorded evidence exactly
(harness `loginCookie` threw `HTTP 500` for `{"actor":"ana"}`; server log showed a clean banner
with no error detail, consistent with an empty-body unhandled error).

**Blast radius — all of `JdbcSessionStore`, i.e. the real-PG path only:**

| Method | Effect |
|---|---|
| `issue` | every `POST /dark-forest/test-session` (all synthetic logins) → 500 |
| `resolve` | every cookie resolution (WS upgrade, index) → 500 |
| `liveCount` | health probe → 500 |

`ForestReads` / window polling are **unaffected** (no `Instant` bindings — grep-verified).

**Why the server test suite misses it:** every spec wires `InMemorySessionStore`
(`ServerTestSupport.scala:76`, `HttpSessionSpec`, `WsProtocolSpec`, `ClaimFlowSpec`); no test
touches `JdbcSessionStore` or real-PG sessions. The bug surfaces only against a real PostgreSQL —
exactly the e2e path.

## 2. Empirical reproduction (narrowest)

Real PostgreSQL 16 (disposable, D-owned distinct label `df-diag-500=true`, loopback-only random
port, synthetic one-off creds — **removed after the run**; no shared lifecycle script/state/creds),
the pinned pgjdbc 42.7.7 jar from the build's coursier cache, JDK 21 single-file launcher
(**no sbt, no build**):

```
$ java -cp postgresql-42.7.7.jar Diag500.java jdbc:postgresql://127.0.0.1:<port>/diag500 <user> <pass>
[1] table+index created: OK
[2] setObject(Instant) FAILED: org.postgresql.util.PSQLException: Can't infer the SQL type to use
    for an instance of java.time.Instant. Use setObject() with an explicit Types value to specify
    the type to use.
[3] INSERT setObject(Instant,...) FAILED: PSQLException: Can't infer the SQL type ... (same)
[4] DELETE setObject(Timestamp): OK
[5] INSERT setObject(Timestamp,...): OK
[6] resolve SELECT setObject(Timestamp): OK row=ana
[7] setObject(Instant, Types.OTHER): UNEXPECTEDLY OK
```

`Diag500.java` (appendix) replays the exact statement sequence of `JdbcSessionStore.issue`
against the real DDL from `init`. [2]/[3] are the failure; [4]–[6] prove the fix shape.
Note [7]: `setObject(Instant, Types.OTHER)` also succeeds (unknown-literal string cast) — the
error message's suggested workaround technically works, but **do not use it**; `Timestamp` is the
explicit, side-effect-free fix.

## 3. Server fix (executor C's tree) — **WIRED, verified in source by D**

Wrap `Instant` in `java.sql.Timestamp` at the JDBC boundary in `JdbcSessionStore`
(`SessionStore.scala`). C's implementation (verified 2026-12-22) matches this exact shape:

```scala
// update helper (~line 168) — converts any Instant param at the boundary:
private def update(connection: java.sql.Connection, sql: String, params: List[Any]): Unit =
  val statement = connection.prepareStatement(sql)
  try
    params.zipWithIndex.foreach { case (value, index) =>
      statement.setObject(index + 1, value match
        case i: java.time.Instant => java.sql.Timestamp.from(i)
        case other                => other)
    }
    statement.executeUpdate()
  finally statement.close()

// resolve (~line 143):  statement.setObject(2, java.sql.Timestamp.from(Instant.now()))
// liveCount (~line 157): statement.setObject(1, java.sql.Timestamp.from(Instant.now()))
```

## 4. Regression checks

1. **Static (no build):** DONE by D — `SessionStore.scala` no longer binds a raw `Instant` to
   `setObject`; all three JDBC-bound timestamp sites wrap in `Timestamp.from(...)`.
2. **e2e (existing gate — no new gate needed; suite already fails hard on this bug):**
   `loginCookie` throws → case crash → `case-execution` failure + coverage inventory reports all
   missing observations → run fails (observed 2026-12-22). After the fix,
   `./verify e2e --case claim-race` must get past the first synthetic login (ana) and complete;
   `./verify e2e` (all 4 cases) must pass the coverage inventory. **D runs only on explicit
   coordinator handoff of the build slot.**
3. **JDBC-level (optional, build-free):** the appendix probe's [4]–[6] already prove the fix
   shape against the real driver; re-running [2]/[3] still fails by design (they test raw driver
   behaviour, not the fixed server code).

## 5. Harness-side change applied (D's tree; diagnostic only, no test semantics changed)

`e2e/harness/browser.mjs` `loginCookie` now includes a bounded (512-byte), sanitized response-body
excerpt in the thrown error, so future failures of this endpoint are self-describing:
`test-session for synthetic actor ana failed: HTTP 500 body="..."`. All tests and gates intact.

## 6. Evidence trail (sanitized)

- Failure evidence: `target/verification/e2e-20261222T230946Z-seed21627-claim-race/` —
  `cases/claim-race/observations.json` + `junit.xml` record the `case-execution` failure with the
  sanitized harness error; `logs/server-attempt-1.log` shows the clean banner/seed and no
  server-side error detail (http4s does not log unhandled route errors — consistent with the
  empty-body 500).
- Static: `ServerApp.testSession` route (single throw path) → `SessionStore.scala` (three
  `Instant` sites) → `JdbcPool.inTransaction` (rollback + re-raise) → pgjdbc 42.7.7
  `PgPreparedStatement` constant pool (no `java/time/Instant`; "Can't infer" fallback string
  present).
- No private logs, credentials, cookies or env files were inspected or printed; the diagnostic PG
  used synthetic one-off credentials and was removed after the run. No sbt/entry point invoked.

## Appendix — Diag500.java (re-run recipe above)

```java
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Instant;

/**
 * Diagnosis probe for [M1-D-500]: HTTP 500 on POST /dark-forest/test-session.
 * Reproduces JdbcSessionStore.issue's exact JDBC sequence against a real PG
 * with the pinned pgjdbc 42.7.7. No sbt, no repo writes.
 * Usage: java -cp <pgjdbc.jar> Diag500.java <jdbc-url> <user> <password>
 */
public class Diag500 {
    public static void main(String[] args) throws Exception {
        String url = args[0], user = args[1], pass = args[2];
        try (Connection conn = DriverManager.getConnection(url, user, pass)) {
            try (Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE IF NOT EXISTS df_server_test_sessions ("
                        + "token_hash CHAR(64) PRIMARY KEY, actor VARCHAR(64) NOT NULL, "
                        + "created_at TIMESTAMPTZ NOT NULL, expires_at TIMESTAMPTZ NOT NULL)");
                st.execute("CREATE INDEX IF NOT EXISTS df_server_test_sessions_expires "
                        + "ON df_server_test_sessions (expires_at)");
            }
            System.out.println("[1] table+index created: OK");

            // (A) NARROWEST REPRO — exactly JdbcSessionStore.update for issue()'s DELETE.
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM df_server_test_sessions WHERE expires_at < ?")) {
                ps.setObject(1, Instant.now());
                ps.executeUpdate();
                System.out.println("[2] setObject(Instant): UNEXPECTEDLY OK");
            } catch (SQLException e) {
                System.out.println("[2] setObject(Instant) FAILED: "
                        + e.getClass().getName() + ": " + e.getMessage());
            }

            // (B) issue()'s INSERT shape with raw Instant.
            try (PreparedStatement ps = conn.prepareStatement(
                    "INSERT INTO df_server_test_sessions (token_hash, actor, created_at, expires_at) "
                            + "VALUES (?, ?, ?, ?)")) {
                ps.setString(1, "0".repeat(64));
                ps.setString(2, "ana");
                ps.setObject(3, Instant.now());
                ps.setObject(4, Instant.now().plusSeconds(3600));
                ps.executeUpdate();
                System.out.println("[3] INSERT setObject(Instant,...): UNEXPECTEDLY OK");
            } catch (SQLException e) {
                System.out.println("[3] INSERT setObject(Instant,...) FAILED: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }

            // (C) THE FIX SHAPE — Timestamp.from(instant) through setObject.
            Timestamp now = Timestamp.from(Instant.now());
            Timestamp exp = Timestamp.from(Instant.now().plusSeconds(3600));
            try (PreparedStatement del = conn.prepareStatement(
                    "DELETE FROM df_server_test_sessions WHERE expires_at < ?")) {
                del.setObject(1, now);
                del.executeUpdate();
                System.out.println("[4] DELETE setObject(Timestamp): OK");
            }
            try (PreparedStatement ins = conn.prepareStatement(
                    "INSERT INTO df_server_test_sessions (token_hash, actor, created_at, expires_at) "
                            + "VALUES (?, ?, ?, ?)")) {
                ins.setString(1, "0".repeat(64));
                ins.setString(2, "ana");
                ins.setObject(3, now);
                ins.setObject(4, exp);
                ins.executeUpdate();
                System.out.println("[5] INSERT setObject(Timestamp,...): OK");
            }
            try (PreparedStatement sel = conn.prepareStatement(
                    "SELECT actor FROM df_server_test_sessions WHERE token_hash = ? AND expires_at > ?")) {
                sel.setString(1, "0".repeat(64));
                sel.setObject(2, now);
                try (ResultSet rs = sel.executeQuery()) {
                    System.out.println("[6] resolve SELECT setObject(Timestamp): OK row="
                            + (rs.next() ? rs.getString(1) : "none"));
                }
            }

            // (D) control: the error message's suggested Types.OTHER workaround.
            try (PreparedStatement ps = conn.prepareStatement(
                    "DELETE FROM df_server_test_sessions WHERE expires_at < ?")) {
                ps.setObject(1, Instant.now(), java.sql.Types.OTHER);
                ps.executeUpdate();
                System.out.println("[7] setObject(Instant, Types.OTHER): UNEXPECTEDLY OK");
            } catch (SQLException e) {
                System.out.println("[7] setObject(Instant, Types.OTHER) FAILED: "
                        + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        System.out.println("DIAG500 DONE");
    }
}
```
