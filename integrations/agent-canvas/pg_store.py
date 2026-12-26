"""Real PostgreSQL locking SQL for the Canvas ownership guard.

Stdlib surface only: executes through an INJECTED DB-API connection factory
(PEP 249, `%s` paramstyle; NO driver is imported here and no PostgreSQL
integration has been executed in this workspace — SQL shape is verified only
via a fake DB-API in the tests).

Transactional contract (coordinator findings N2-1/N3):
* EXPLICIT transaction, FAIL CLOSED: `autocommit` is forced off and the mode
  is verified; a failed setup (autocommit, BEGIN, timeout statements) raises
  and the borrowed connection is CLOSED — a guard transaction never runs
  without its lock scope. Errors are never swallowed.
* Bounded waits: `SET LOCAL lock_timeout` / `SET LOCAL statement_timeout`
  (validated integer milliseconds, clamped) so a guard never holds a queue or
  a lock unbounded.
* Locks: the conversation row `SELECT ... FOR UPDATE`, and the actor's
  membership rows `SELECT ... FOR UPDATE` (same locking style the checkout's
  PgStore uses for membership_grants), both held until commit/rollback.
* Malformed rows/flags are rejected (fail closed), never silently accepted.
* Commit failures are PROPAGATED to the guard, which contains them as
  outcome-unknown quarantine (never raw-escaped, never blind-resent);
  rollback failures are contained by the guard and never mask a denial.
* Scopes: every statement is scoped by the canonical row facts (forest /
  workspace resolved server-side), never by caller hints.
* Release: cursors are closed in `finally`; the connection is committed or
  rolled back and CLOSED in `finally` — including on error paths.

Grant labels are the exact persisted strings (`Read`, `Manage`, ...; see
canvas_contract.GRANT_*). This module performs NO writes to Dark Forest
tables by itself; ownership mutations remain the K1 store's domain. No
durable external receipt is claimed anywhere here.
"""

from __future__ import annotations

from typing import Callable, Optional

# Bounded defaults (milliseconds); clamped to [1, 60000].
DEFAULT_LOCK_TIMEOUT_MS = 2000
DEFAULT_STATEMENT_TIMEOUT_MS = 5000
_TIMEOUT_MAX_MS = 60000


class CanvasGuardSql:
    """The exact locking statements, centralized and parameterized."""

    LOCK_CONVERSATION = (
        "SELECT conversation_id, forest_id, workspace_id, status, "
        "       archived, hidden, owner_id, claim_rev "
        "FROM conversations "
        "WHERE conversation_id = %s "
        "FOR UPDATE"
    )

    LOCK_MEMBERSHIP = (
        "SELECT permission "
        "FROM membership_grants "
        "WHERE forest_id = %s AND actor_id = %s AND workspace_id = %s "
        "FOR UPDATE"
    )

    COLUMNS = (
        "conversation_id",
        "forest_id",
        "workspace_id",
        "status",
        "archived",
        "hidden",
        "owner_id",
        "claim_rev",
    )

    @staticmethod
    def _clamp_ms(value: object, default: int) -> int:
        try:
            ms = int(value)
        except (TypeError, ValueError):
            ms = default
        return max(1, min(_TIMEOUT_MAX_MS, ms))

    @staticmethod
    def timeout_statements(lock_timeout_ms=DEFAULT_LOCK_TIMEOUT_MS,
                           statement_timeout_ms=DEFAULT_STATEMENT_TIMEOUT_MS) -> tuple:
        """Two SET LOCAL statements with validated integer millisecond literals."""
        lock = CanvasGuardSql._clamp_ms(lock_timeout_ms, DEFAULT_LOCK_TIMEOUT_MS)
        stmt = CanvasGuardSql._clamp_ms(statement_timeout_ms, DEFAULT_STATEMENT_TIMEOUT_MS)
        return (
            f"SET LOCAL lock_timeout = {lock}",
            f"SET LOCAL statement_timeout = {stmt}",
        )


class _GuardTx:
    """One explicit guard transaction owning its connection (closed in finally).

    Setup is fail-closed: any failure to establish the transactional lock
    scope raises AND closes the borrowed connection. Nothing is swallowed.
    """

    def __init__(self, conn, timeouts: tuple) -> None:
        self._conn = conn
        self._timeouts = timeouts
        self._finished = False
        self._closed = False
        try:
            self._conn.autocommit = False
            # verify the mode was actually applied; never proceed unverified
            mode = getattr(self._conn, "autocommit", None)
            if mode is not False:
                raise RuntimeError(
                    f"transaction mode unverified: autocommit={mode!r}"
                )
            cur = self._conn.cursor()
            try:
                cur.execute("BEGIN")  # explicit; a failure here is fatal
                for sql in self._timeouts:
                    cur.execute(sql)
            finally:
                try:
                    cur.close()
                except Exception:
                    pass
        except BaseException:
            # setup failed: close the borrowed connection, fail closed
            try:
                self._conn.close()
            except Exception:
                pass
            self._closed = True
            raise

    def _cursor_execute(self, sql: str, params: tuple):
        cur = self._conn.cursor()
        try:
            cur.execute(sql, params)
            return cur
        except BaseException:
            try:
                cur.close()
            except Exception:
                pass
            raise

    def lock_conversation(self, conversation_id: str) -> Optional[dict]:
        cur = self._cursor_execute(CanvasGuardSql.LOCK_CONVERSATION, (conversation_id,))
        try:
            row = cur.fetchone()
        finally:
            cur.close()
        if row is None:
            return None
        if not isinstance(row, tuple) or len(row) != len(CanvasGuardSql.COLUMNS):
            raise RuntimeError("malformed conversation row shape")
        if row[0] != conversation_id:
            raise RuntimeError("conversation row id mismatch")
        return dict(zip(CanvasGuardSql.COLUMNS, row))

    def lock_membership(self, forest_id: str, actor_id: str, workspace_id: str) -> set:
        cur = self._cursor_execute(
            CanvasGuardSql.LOCK_MEMBERSHIP, (forest_id, actor_id, workspace_id)
        )
        try:
            rows = cur.fetchall()
        finally:
            cur.close()
        labels = set()
        for r in rows:
            if not isinstance(r, tuple) or len(r) != 1 or not isinstance(r[0], str):
                raise RuntimeError("malformed membership row shape")
            labels.add(r[0])
        return labels

    def execute(self, sql: str, params: tuple) -> None:
        cur = self._cursor_execute(sql, params)
        cur.close()

    def _finish(self, commit: bool) -> None:
        """Commit/rollback and ALWAYS release the connection.

        A commit failure is propagated (the guard contains it as outcome-
        unknown quarantine); a rollback failure is propagated only after the
        connection release is attempted, so it can never skip the close.
        """
        if self._finished:
            return
        self._finished = True
        error: Optional[BaseException] = None
        try:
            if commit:
                self._conn.commit()
            else:
                self._conn.rollback()
        except BaseException as exc:  # contained by caller; still release
            error = exc
        finally:
            if not self._closed:
                self._closed = True
                try:
                    self._conn.close()
                except Exception:
                    pass
        if error is not None:
            raise error

    def commit(self) -> None:
        self._finish(commit=True)

    def rollback(self) -> None:
        self._finish(commit=False)

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        if exc_type is None:
            self.commit()
        else:
            self.rollback()
        return False


class PostgresGuardStore:
    """GuardStore over an injected DB-API connection factory.

    Each guard transaction borrows one connection and OWNS it for the
    transaction's lifetime: it is committed/rolled back and closed in
    `finally`. The factory must hand out a dedicated connection (a pool is
    the deployment's responsibility; nothing here is shared across guards).
    """

    def __init__(
        self,
        connect: Callable,
        lock_timeout_ms: int = DEFAULT_LOCK_TIMEOUT_MS,
        statement_timeout_ms: int = DEFAULT_STATEMENT_TIMEOUT_MS,
    ) -> None:
        self._connect = connect
        self._timeouts = CanvasGuardSql.timeout_statements(
            lock_timeout_ms, statement_timeout_ms
        )

    def transaction(self) -> _GuardTx:
        conn = self._connect()
        # _GuardTx.__init__ closes the connection itself on ANY setup failure
        # (fail closed); no double-close here.
        return _GuardTx(conn, self._timeouts)
