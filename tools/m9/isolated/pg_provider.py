"""Loopback-only PostgreSQL provider for the isolated M9 acceptance fixture.

Coordinator-run, isolated loopback live acceptance ONLY. This module supplies the
database boundary the native Python routes in ``tools/m9/bridge/df_native.py``
(sync: ``sync_pool.connection()`` / ``conn.transaction()`` / ``execute().fetchmany``)
and ``tools/m9/bridge/df_creation.py`` (async: ``pool.connection()`` /
``conn.transaction()`` / ``await (await conn.execute(...)).fetchmany/fetchall``)
run against on the SAME guard-owned PostgreSQL as the Scala store.

Constraints honoured by construction:
  * NO psycopg and no third-party driver: stdlib + the system ``libpq.so.5``
    via ctypes (the proven shape of ``tools/m9/native/backend/tests/pg_boundary.py``).
  * LOOPBACK ONLY: hostaddr is the fixed literal ``127.0.0.1``; username and
    database are the fixed literals ``darkforest``; only the guarded fixture
    ``port`` and the password are parameters.
  * PARAMETERIZED ONLY: SQL text reaches libpq verbatim; user values travel as
    ``PQexecParams`` parameter values (never interpolated into SQL). The sole
    rewrite is the DB-API ``%s`` placeholder -> ``$n``; a placeholder/argument
    count mismatch fails closed. ``BEGIN``/``COMMIT``/``ROLLBACK`` are internal
    constants.
  * NO LEAKS: the password is held only for the pool lifetime, never appears in
    ``repr``, logs or exceptions; libpq diagnostic text is never surfaced — every
    failure is a generic ``PgProviderError``. No shell, no subprocess, no files.
  * Importable on Python 3.12 with libpq absent: the shared library is loaded
    lazily on the first ``pools()`` call, never at import.

Interface (exactly as the bridges consume it)::

    from tools.m9.isolated import pg_provider  # or importlib by path
    sync_pool, pool = pg_provider.pools(port, password)

    # sync (df_native)
    with sync_pool.connection() as conn, conn.transaction():
        rows = conn.execute('SELECT ... WHERE x=%s', (value,)).fetchmany(2)

    # async (df_creation)
    async with pool.connection() as conn, conn.transaction():
        rows = await (await conn.execute('SELECT ... WHERE x=%s', (v,))).fetchmany(2)
        all_rows = await (await conn.execute('SELECT ...')).fetchall()

Semantics:
  * ``pool.connection()`` creates a NEW connection per call (closed on exit —
    success or failure); one connection per transaction, never shared.
  * ``conn.transaction()`` is a real ``BEGIN``/``COMMIT``/``ROLLBACK`` block on
    that connection; nesting is refused (fail closed).
  * Bare async connections (no ``transaction()``) run statements in autocommit:
    writes are durable when the statement commits, and the connection context
    commits any open transaction on normal exit (psycopg-pool parity) and closes
    on both paths.
  * Typed decoding (closed set): bool, int2/int4/int8, uuid, text/varchar/name,
    timestamptz/timestamp/date, float4/float8, bytea, and the common PG array
    OIDs (elements decoded by their element type; ``NULL`` -> ``None``). numeric
    decodes to its EXACT text (no precision loss). Exotic values (e.g. infinite
    timestamps, unknown array OIDs) fall back to their lossless text form.
  * Typed encoding: str/bytes, int, float, bool, UUID, datetime (naive treated
    as UTC), and one-dimensional list/tuple -> PG array literal (``NULL``
    elements supported). Anything else fails closed.

Limitations (fixture-grade, deliberate):
  * The "pool" is a connection factory (new connection per call) — correct for
    the isolated loopback acceptance load; there is no reuse/health-check machinery.
  * Async operations bridge to the synchronous libpq call via ``asyncio.to_thread``;
    a single connection must still be used by one task at a time (as the bridges do).
  * ``%s`` is the only placeholder form; a literal ``%`` inside bridge SQL must be
    avoided (the current bridge SQL contains none).
  * Array parameters are one-dimensional; array results are decoded by the closed
    OID map (unknown array OIDs stay text).
"""
from __future__ import annotations

import asyncio
import re
from contextlib import asynccontextmanager, contextmanager
from ctypes import CDLL, c_char_p, c_int, c_void_p, POINTER
from datetime import date, datetime, timezone
from uuid import UUID

__all__ = ['pools', 'PgProviderError', 'SyncPool', 'AsyncPool',
           'SyncConnection', 'AsyncConnection']

# Fixed fixture identity (NEVER parameters, NEVER overridable here).
_HOSTADDR = '127.0.0.1'
_USER = 'darkforest'
_DATABASE = 'darkforest'
_LIBPQ = 'libpq.so.5'
_CONNECT_TIMEOUT_S = '5'
# Bounded statement/lock budgets so a fixture query can never hold the guard DB.
_SERVER_OPTIONS = '-c statement_timeout=5000 -c lock_timeout=1500'

# libpq result statuses we accept: COMMAND_OK, TUPLES_OK.
_STATUS_COMMAND_OK = 1
_STATUS_TUPLES_OK = 2

# Type OIDs (pg_type). Decoding is a CLOSED set; anything else stays text.
_OID_BOOL = 16
_OID_BYTEA = 17
_OID_CHAR = 18
_OID_NAME = 19
_OID_INT2 = 21
_OID_INT4 = 23
_OID_INT8 = 20
_OID_TEXT = 25
_OID_FLOAT4 = 700
_OID_FLOAT8 = 701
_OID_DATE = 1082
_OID_VARCHAR = 1043
_OID_TIMESTAMP = 1114
_OID_TIMESTAMPTZ = 1184
_OID_NUMERIC = 1700
_OID_UUID = 2950
_TEXT_OIDS = frozenset({_OID_CHAR, _OID_NAME, _OID_TEXT, _OID_VARCHAR})
_INT_OIDS = frozenset({_OID_INT2, _OID_INT4, _OID_INT8})
_TIMESTAMP_OIDS = frozenset({_OID_DATE, _OID_TIMESTAMP, _OID_TIMESTAMPTZ})
# Array OID -> element OID (pg_type). Unknown array OIDs decode to text elements.
_ARRAY_ELEM = {
    1000: _OID_BOOL, 1001: _OID_BYTEA, 1002: _OID_CHAR, 1003: _OID_NAME,
    1004: _OID_INT2, 1007: _OID_INT4, 1009: _OID_TEXT, 1015: _OID_VARCHAR,
    1021: _OID_FLOAT4, 1022: _OID_FLOAT8, 1115: _OID_TIMESTAMP,
    1185: _OID_TIMESTAMPTZ, 2951: _OID_UUID,
}


class PgProviderError(RuntimeError):
    """Sanitized provider failure.

    The message is ALWAYS a fixed generic constant: it never carries libpq
    diagnostic text, SQL, connection parameters, the password or row content.
    """


# ---------------------------------------------------------------------------
# libpq bindings (lazy: module import must succeed without libpq present)
# ---------------------------------------------------------------------------

class _Bindings:
    """The closed set of libpq entry points this provider uses."""

    def __init__(self):
        lib = CDLL(_LIBPQ)

        def fn(name, result, *args):
            invoke = getattr(lib, 'PQ' + name)
            invoke.restype, invoke.argtypes = result, list(args)
            return invoke

        ptr, text, n = c_void_p, c_char_p, c_int
        self.connectdb = fn('connectdbParams', ptr, POINTER(text), POINTER(text), n)
        self.status = fn('status', n, ptr)
        self.finish = fn('finish', None, ptr)
        self.exec_params = fn('execParams', ptr, ptr, text, n, ptr, POINTER(text), ptr, ptr, n)
        self.result_status = fn('resultStatus', n, ptr)
        self.clear = fn('clear', None, ptr)
        self.ntuples = fn('ntuples', n, ptr)
        self.nfields = fn('nfields', n, ptr)
        self.getvalue = fn('getvalue', text, ptr, n, n)
        self.getisnull = fn('getisnull', n, ptr, n, n)
        self.ftype = fn('ftype', n, ptr, n)


_bindings = None


def _libpq():
    global _bindings
    if _bindings is None:
        _bindings = _Bindings()  # idempotent attribute sets; safe under racing first calls
    return _bindings


def _connect(port, password):
    """Open ONE loopback connection. Fails closed with a generic error; the
    libpq error text is never read (it could name connection parameters)."""
    b = _libpq()
    opts = (
        ('hostaddr', _HOSTADDR), ('port', str(port)), ('dbname', _DATABASE),
        ('user', _USER), ('password', password),
        ('connect_timeout', _CONNECT_TIMEOUT_S), ('options', _SERVER_OPTIONS),
    )
    keys = (c_char_p * (len(opts) + 1))(*(k.encode() for k, _ in opts), None)
    values = (c_char_p * (len(opts) + 1))(*(v.encode('utf-8') for _, v in opts), None)
    handle = b.connectdb(keys, values, 0)
    if not handle or b.status(handle) != 0:
        if handle:
            b.finish(handle)
        raise PgProviderError('database connection failed')
    return handle


# ---------------------------------------------------------------------------
# parameter encoding (values ONLY travel as PQexecParams values)
# ---------------------------------------------------------------------------

def _scalar_text(value):
    if isinstance(value, bool):  # BEFORE int: bool IS an int subclass
        return 'true' if value else 'false'
    if isinstance(value, int):
        return str(value)
    if isinstance(value, float):
        return repr(value)
    if isinstance(value, UUID):
        return str(value)
    if isinstance(value, datetime):
        aware = value if value.tzinfo is not None else value.replace(tzinfo=timezone.utc)
        return aware.isoformat(' ')
    if isinstance(value, date):
        return value.isoformat()
    if isinstance(value, str):
        return value
    raise PgProviderError('unsupported parameter type')


def _encode_array(seq):
    """One-dimensional PG array literal; every element quoted+escaped, NULL allowed."""
    out = ['{']
    for i, item in enumerate(seq):
        if i:
            out.append(',')
        if item is None:
            out.append('NULL')
        else:
            escaped = _scalar_text(item).replace('\\', '\\\\').replace('"', '\\"')
            out.append('"')
            out.append(escaped)
            out.append('"')
    out.append('}')
    return ''.join(out)


def _encode_param(value):
    if isinstance(value, (list, tuple)):
        return _encode_array(value).encode('utf-8')
    if isinstance(value, (bytes, bytearray, memoryview)):
        return bytes(value)
    return _scalar_text(value).encode('utf-8')  # None handled by the caller (SQL NULL)


def _prepare(sql, args):
    """Rewrite ONLY the %s placeholders to $n (structure, never values) and encode
    every argument. A placeholder/argument count mismatch fails closed."""
    if isinstance(args, (str, bytes, bytearray)):
        raise PgProviderError('args must be a sequence of values')
    values = list(args)
    placeholders = len(re.findall('%s', sql))
    if placeholders != len(values):
        raise PgProviderError('parameter count mismatch')
    counter = iter(range(1, placeholders + 1))
    dollar = re.sub('%s', lambda _: '$' + str(next(counter)), sql)
    encoded = [(None if v is None else _encode_param(v)) for v in values]
    array = (c_char_p * len(encoded))(*encoded) if encoded else None
    return dollar.encode('utf-8'), len(encoded), array


# ---------------------------------------------------------------------------
# result decoding (closed typed set; lossless text fallback)
# ---------------------------------------------------------------------------

def _decode_timestamp(text):
    try:
        return datetime.fromisoformat(text)
    except ValueError:
        return text  # exotic forms (e.g. 'infinity'): lossless text


def _decode_bytea(text):
    if text.startswith('\\x'):
        try:
            return bytes.fromhex(text[2:])
        except ValueError:
            return text
    return text


def _decode_array(text, elem_oid):
    if not (text.startswith('{') and text.endswith('}')):
        raise PgProviderError('array decode failed')
    inner = text[1:-1]
    if inner == '':
        return []
    items = []
    i = 0
    n = len(inner)
    while i < n:
        if inner[i] == '"':
            i += 1
            buf = []
            while i < n:
                ch = inner[i]
                if ch == '\\':
                    if i + 1 >= n:
                        raise PgProviderError('array decode failed')
                    buf.append(inner[i + 1])
                    i += 2
                elif ch == '"':
                    i += 1
                    break
                else:
                    buf.append(ch)
                    i += 1
            else:
                raise PgProviderError('array decode failed')
            items.append(_decode_elem(''.join(buf), elem_oid))
        else:
            j = i
            while j < n and inner[j] != ',':
                j += 1
            token = inner[i:j]
            items.append(None if token == 'NULL' else _decode_elem(token, elem_oid))
            i = j + 1
    return items


def _decode_elem(text, oid):
    if oid == _OID_BOOL:
        return text == 't'
    if oid in _INT_OIDS:
        try:
            return int(text)
        except ValueError:
            return text
    if oid == _OID_UUID:
        try:
            return UUID(text)
        except ValueError:
            return text
    if oid in (_OID_FLOAT4, _OID_FLOAT8):
        try:
            return float(text)
        except ValueError:
            return text
    if oid == _OID_BYTEA:
        return _decode_bytea(text)
    if oid == _OID_DATE:
        try:
            return date.fromisoformat(text)
        except ValueError:
            return text
    if oid in _TIMESTAMP_OIDS:
        return _decode_timestamp(text)
    return text


def _decode(oid, text):
    if oid == _OID_BOOL:
        return text == 't'
    if oid in _INT_OIDS:
        try:
            return int(text)
        except ValueError:
            return text  # lossless fallback (never fail a read on an exotic value)
    if oid == _OID_UUID:
        try:
            return UUID(text)
        except ValueError:
            return text
    if oid in (_OID_FLOAT4, _OID_FLOAT8):
        try:
            return float(text)
        except ValueError:
            return text
    if oid == _OID_BYTEA:
        return _decode_bytea(text)
    if oid == _OID_NUMERIC:
        return text  # EXACT text: no precision loss
    if oid == _OID_DATE:
        try:
            return date.fromisoformat(text)
        except ValueError:
            return text
    if oid in _TIMESTAMP_OIDS:
        return _decode_timestamp(text)
    if oid in _ARRAY_ELEM:
        return _decode_array(text, _ARRAY_ELEM[oid])
    if oid in _TEXT_OIDS:
        return text
    return text  # unknown: lossless text (json/binary/etc. stay verbatim)


def _materialize(b, result):
    """Decode every row of a TUPLES_OK result into tuples (caller clears)."""
    height, width = b.ntuples(result), b.nfields(result)
    oids = [b.ftype(result, c) for c in range(width)]
    rows = []
    for r in range(height):
        row = []
        for c in range(width):
            if b.getisnull(result, r, c):
                row.append(None)
            else:
                raw = b.getvalue(result, r, c)
                try:
                    text = raw.decode('utf-8')
                except UnicodeDecodeError:
                    raise PgProviderError('result decode failed') from None
                row.append(_decode(oids[c], text))
        rows.append(tuple(row))
    return rows


def _run(b, handle, sql_bytes, n_params, values):
    """One parameterized query -> decoded rows. The PGresult is ALWAYS cleared."""
    result = b.exec_params(handle, sql_bytes, n_params, None, values, None, None, 0)
    if not result:
        raise PgProviderError('query failed')
    try:
        if b.result_status(result) not in (_STATUS_COMMAND_OK, _STATUS_TUPLES_OK):
            raise PgProviderError('query failed')
        return _materialize(b, result)
    finally:
        b.clear(result)


# ---------------------------------------------------------------------------
# synchronous side (df_native)
# ---------------------------------------------------------------------------

class SyncResult:
    """Materialized single-shot result (libpq rows decoded eagerly)."""

    def __init__(self, rows):
        self._rows = list(rows)

    def fetchmany(self, size):
        if not isinstance(size, int) or isinstance(size, bool) or size < 0:
            raise PgProviderError('invalid fetch size')
        return self._rows[:size]

    def fetchall(self):
        return list(self._rows)

    def __iter__(self):
        return iter(self._rows)

    def __len__(self):
        return len(self._rows)


class SyncConnection:
    """ONE libpq connection. Use one transaction at a time; close() on exit."""

    def __init__(self, port, password):
        self._b = _libpq()
        self._handle = _connect(port, password)
        self._in_tx = False

    def execute(self, sql, args=()):
        if self._handle is None:
            raise PgProviderError('connection closed')
        sql_bytes, n_params, values = _prepare(sql, args)
        return SyncResult(_run(self._b, self._handle, sql_bytes, n_params, values))

    @contextmanager
    def transaction(self):
        if self._in_tx:
            raise PgProviderError('nested transaction refused')
        self.execute('BEGIN')
        self._in_tx = True
        try:
            yield self
        except BaseException:
            self._in_tx = False
            try:
                self.execute('ROLLBACK')
            except PgProviderError:
                pass  # never mask the original failure; close() reclaims the handle
            raise
        else:
            self.execute('COMMIT')
            self._in_tx = False

    def close(self):
        if self._handle is not None:
            self._b.finish(self._handle)
            self._handle = None

    def __enter__(self):
        return self

    def __exit__(self, exc_type, exc, tb):
        self.close()
        return False


class SyncPool:
    """Connection factory (NEW connection per call — never shared, never pooled).

    The password is held only for the pool lifetime and never appears in repr,
    logs or exceptions.
    """

    def __init__(self, port, password):
        self._port = port
        self._password = password

    def __repr__(self):
        return (f'SyncPool(hostaddr={_HOSTADDR!r}, port={self._port}, '
                f'user={_USER!r}, database={_DATABASE!r})')

    @contextmanager
    def connection(self):
        conn = SyncConnection(self._port, self._password)
        try:
            yield conn
        finally:
            conn.close()


# ---------------------------------------------------------------------------
# asynchronous side (df_creation)
# ---------------------------------------------------------------------------

class AsyncCursor:
    """Holds one PGresult until fetched; single use (fetch clears it)."""

    def __init__(self, conn, result, oids, height):
        self._conn = conn
        self._result = result
        self._oids = oids
        self._height = height
        self._done = False

    def _take(self, rows):
        if self._done:
            raise PgProviderError('cursor already consumed')
        self._done = True
        result, self._result = self._result, None
        if self._conn._open is self:
            self._conn._open = None
        self._conn._b.clear(result)
        return rows

    async def fetchmany(self, size):
        if not isinstance(size, int) or isinstance(size, bool) or size < 0:
            raise PgProviderError('invalid fetch size')
        return await asyncio.to_thread(self._fetch, size)

    async def fetchall(self):
        return await asyncio.to_thread(self._fetch, self._height)

    def _fetch(self, size):
        if self._done:
            raise PgProviderError('cursor already consumed')
        b = self._conn._b
        rows = []
        for r in range(min(size, self._height)):
            row = []
            for c, oid in enumerate(self._oids):
                if b.getisnull(self._result, r, c):
                    row.append(None)
                else:
                    raw = b.getvalue(self._result, r, c)
                    try:
                        text = raw.decode('utf-8')
                    except UnicodeDecodeError:
                        raise PgProviderError('result decode failed') from None
                    row.append(_decode(oid, text))
            rows.append(tuple(row))
        return self._take(rows)


class AsyncConnection:
    """ONE libpq connection behind async interfaces.

    Statements run in autocommit unless an explicit ``transaction()`` block is
    open; the connection context commits an open transaction on normal exit and
    always closes. The blocking libpq call is bridged with ``asyncio.to_thread``;
    a single connection must be used by one task at a time (as the bridges do).
    """

    def __init__(self, port, password):
        self._b = _libpq()
        self._handle = _connect(port, password)
        self._in_tx = False
        self._open = None  # the unfetched AsyncCursor, if any

    async def execute(self, sql, args=()):
        return await asyncio.to_thread(self._execute_blocking, sql, args)

    def _execute_blocking(self, sql, args):
        if self._handle is None:
            raise PgProviderError('connection closed')
        # A previous unfetched result is released before the next query.
        if self._open is not None:
            self._open._take([])
        sql_bytes, n_params, values = _prepare(sql, args)
        result = self._b.exec_params(self._handle, sql_bytes, n_params, None, values,
                                     None, None, 0)
        if not result:
            raise PgProviderError('query failed')
        status = self._b.result_status(result)
        if status not in (_STATUS_COMMAND_OK, _STATUS_TUPLES_OK):
            self._b.clear(result)
            raise PgProviderError('query failed')
        height = self._b.ntuples(result)
        oids = [self._b.ftype(result, c) for c in range(self._b.nfields(result))]
        cursor = AsyncCursor(self, result, oids, height)
        self._open = cursor
        return cursor

    @asynccontextmanager
    async def transaction(self):
        if self._in_tx:
            raise PgProviderError('nested transaction refused')
        await self.execute('BEGIN')
        self._in_tx = True
        try:
            yield self
        except BaseException:
            self._in_tx = False
            try:
                await self.execute('ROLLBACK')
            except PgProviderError:
                pass  # never mask the original failure; close reclaims the handle
            raise
        else:
            await self.execute('COMMIT')
            self._in_tx = False

    async def close(self):
        if self._open is not None:
            self._open._take([])
        if self._handle is not None:
            await asyncio.to_thread(self._b.finish, self._handle)
            self._handle = None

    async def __aenter__(self):
        return self

    async def __aexit__(self, exc_type, exc, tb):
        try:
            if exc_type is None and self._in_tx:
                # Safety net for a mis-nested block: the transaction() context
                # normally commits first; never leak an open transaction.
                await self.execute('COMMIT')
                self._in_tx = False
        except PgProviderError:
            pass
        finally:
            await self.close()
        return False


class AsyncPool:
    """Async connection factory (NEW connection per call — never shared)."""

    def __init__(self, port, password):
        self._port = port
        self._password = password

    def __repr__(self):
        return (f'AsyncPool(hostaddr={_HOSTADDR!r}, port={self._port}, '
                f'user={_USER!r}, database={_DATABASE!r})')

    @asynccontextmanager
    async def connection(self):
        conn = await asyncio.to_thread(AsyncConnection, self._port, self._password)
        try:
            yield conn
        finally:
            await conn.close()


# ---------------------------------------------------------------------------
# entry point
# ---------------------------------------------------------------------------

def pools(port, password):
    """Return ``(sync_pool, async_pool)`` for the guarded loopback fixture.

    ``port`` must be a real int in 1..65535 (bools refused); ``password`` must be
    a str. Username/database/hostaddr are the fixed fixture literals above and
    are never parameters. The password is used only to open connections.
    """
    if isinstance(port, bool) or not isinstance(port, int):
        raise PgProviderError('port must be an int')
    if not 1 <= port <= 65535:
        raise PgProviderError('port out of range')
    if not isinstance(password, str):
        raise PgProviderError('password must be a string')
    try:
        _libpq()  # fail fast when libpq.so.5 is unavailable
    except OSError:
        raise PgProviderError('libpq unavailable') from None
    return SyncPool(port, password), AsyncPool(port, password)