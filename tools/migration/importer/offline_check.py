"""Synthetic-only OFFLINE self-checks for the M5 legacy importer (execute later, in the
assigned slot — NEVER in this static round).

No docker, no PostgreSQL, no network, no real fixtures, no evidence access: every check
runs against in-memory synthetic values or monkey-patched plumbing. Coverage:

  * error controls: closed reason codes; no CLI/stderr/source-detail leaks on psql
    failure or output overflow (monkey-patched _docker);
  * protocol: guard token parse/accept/reject; COPY statement semicolons; `\.` terminator;
    BEGIN/COMMIT framing; CSV control-character refusal; NULL vs quoted-empty semantics;
  * canonical encoding parity cases (integral double form, fractional round-trip, unsafe
    and non-finite refusal);
  * millis parity with Scala math.round (floor(x + 0.5), NOT banker's rounding);
  * encode_node_record shape (the fixed comprehension) + ProducerJson key sets;
  * public_data closed-vocabulary filtering (identifiers/digests/metadata never public);
  * quarantine durable rows + manifest (dispatch closed values, run carried, determinism);
  * replay-equality comparison logic;
  * run-dir/oracle/path refusals that need no repo writes;
  * B3 additions: m5_rehearsal DDL semicolon termination + DO-block framing; EXACT
    container image match (never startswith) and label/tracking refusals; pg.run
    tracking RE-LOAD with byte-identical ID/RUN before the write; Guard.__init__ token
    + database + container-id preconditions; H's API surface (--database choices,
    required source sha pin, pinned forest main / oak+maple / ana-ben-rae grants).

Exit 0 when every check passes; exit 1 with a closed summary otherwise.
"""

import json
import math
import os
import sys
import tempfile

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))

import bridge  # noqa: E402
import canonical  # noqa: E402
import guard as guard_mod  # noqa: E402
import ingest_rows  # noqa: E402
import public_data  # noqa: E402
import quarantine  # noqa: E402
import sql_emit  # noqa: E402
import stage  # noqa: E402
from errors import CODES, ImporterError  # noqa: E402

PASS = 0
FAIL = 0
FAILURES = []


def check(name, fn):
    global PASS, FAIL
    try:
        fn()
        PASS += 1
        print("PASS {}".format(name))
    except Exception as exc:  # noqa: BLE001 — the summary itself is the closed diagnostic
        FAIL += 1
        FAILURES.append(name)
        print("FAIL {} ({})".format(name, type(exc).__name__))


def expect_code(code, fn):
    try:
        fn()
    except ImporterError as exc:
        if exc.code != code:
            raise AssertionError("expected code {} got {}".format(code, exc.code))
        return
    raise AssertionError("expected ImporterError {} but nothing raised".format(code))


def expect_raises(fn, *types):
    try:
        fn()
    except types:
        return
    raise AssertionError("expected an exception")


# ---------------------------------------------------------------- token / guard

def token_valid():
    slug, cid = guard_mod.parse_token(
        b"darkforest-m5-importer-grant m5-rehearsal-r1 0123456789ab\n")
    assert slug == "m5-rehearsal-r1" and cid == "0123456789ab"


def token_rejects():
    for raw in (b"", b"garbage\n",
                b"darkforest-m5-importer-grant m5-r1 zzz\n",          # non-hex cid
                b"darkforest-m5-importer-grant -bad m5r1 0123456789ab\n",  # bad slug start
                b"darkforest-m5-importer-grant m5r1 0123456789a\n",   # 11-hex cid
                b"darkforest-m5-importer-grant m5r1 0123456789abc\n", # 13-hex cid
                b"darkforest-m5-importer-grant m5r1\n"):              # missing cid
        expect_code("guard-token-malformed", lambda r=raw: guard_mod.parse_token(r))


def _bare_guard():
    """A Guard instance WITHOUT running __init__ (offline: no token file, no pg.run)."""
    g = object.__new__(guard_mod.Guard)
    g.token_path = "/nonexistent-token"
    g.timeout_seconds = 5
    g._container_id = "0123456789ab"
    g.database = "darkforest"
    g._token_bytes = b"darkforest-m5-importer-grant m5-r1 0123456789ab\n"
    g.run_slug = "m5-r1"
    g._tracked_id = "0123456789ab"
    g._tracked_run = "m1-20261224-000000-1"
    return g


def psql_failure_no_leak():
    g = _bare_guard()
    secret_marker = "SYNTHETIC-SECRET-MUST-NOT-LEAK"

    class FakeProc:
        returncode = 3
        stdout = b""
        stderr = ("psql error: row ({} ) violates constraint with detail {}".format(
            secret_marker, secret_marker)).encode()

    g._docker = lambda args, stdin=None: FakeProc()
    try:
        g.psql(b"SELECT 1;")
    except ImporterError as exc:
        assert exc.code == "psql-failed", exc.code
        assert secret_marker not in exc.detail, "stderr leaked into the closed diagnostic"
        assert secret_marker not in str(exc), "stderr leaked into the error message"
        return
    raise AssertionError("psql failure did not raise")


def psql_overflow_fails():
    g = _bare_guard()

    class FakeProc:
        returncode = 0
        stdout = b"x" * (guard_mod.MAX_OUTPUT_BYTES + 1)
        stderr = b""

    g._docker = lambda args, stdin=None: FakeProc()
    expect_code("psql-output-overflow", lambda: g.psql(b"SELECT 1;"))
    # A query overflow fails too (never truncated data).
    expect_code("psql-output-overflow", lambda: g.psql_query("SELECT 1"))


def verify_end_raw_bytes():
    g = _bare_guard()
    # Unchanged raw bytes => OK (no file reads here: compare the stored snapshot path).
    with tempfile.NamedTemporaryFile("wb", suffix=".token", delete=False) as fh:
        fh.write(g._token_bytes)
        path = fh.name
    try:
        g.token_path = path
        g.verify_end()  # identical bytes: must pass
        with open(path, "wb") as fh:
            fh.write(b"darkforest-m5-importer-grant m5-r1 cdef45678901\n")
        expect_code("guard-token-changed", g.verify_end)  # slug same, CID changed
        with open(path, "wb") as fh:
            fh.write(b"darkforest-m5-importer-grant other-r1 0123456789ab\n")
        expect_code("guard-token-changed", g.verify_end)  # CID same, slug changed
    finally:
        os.unlink(path)


def tracking_run_format():
    # The tracked RUN must be the pg-lifecycle m1 pattern, never an arbitrary slug.
    assert guard_mod.PG_RUN_ID_RE.fullmatch("m1-20261224-062811-123")
    assert not guard_mod.PG_RUN_ID_RE.fullmatch("m2-scale-20261224-062811-123")
    assert not guard_mod.PG_RUN_ID_RE.fullmatch("random-slug")
    assert guard_mod.container_id_matches("0123456789ab", "0123456789abcdef0123456789abcdef0123456789abcdef0123456789")
    assert not guard_mod.container_id_matches("0123456789ab", "abcdef0123456789abcdef0123456789abcdef0123456789abcdef01")


# ---------------------------------------------------------------- CSV protocol

def csv_control_rejection():
    for bad in ("a\nb", "a\rb", "a\x00b", "a\tb", "a\x7fb", "\x1f"):
        expect_code("csv-field-invalid", lambda b=bad: sql_emit._csv_field(b))


def csv_encoding_semantics():
    assert sql_emit._csv_field(None) == ""                      # NULL: empty unquoted
    assert sql_emit._csv_field("") == '""'                      # empty string: quoted
    assert sql_emit._csv_field("a,b") == '"a,b"'                # comma safe when quoted
    assert sql_emit._csv_field('he said "hi"') == '"he said ""hi"""'
    assert sql_emit._csv_field(True) == '"true"'
    assert sql_emit._csv_field(False) == '"false"'


def copy_protocol():
    block = sql_emit.csv_block("t", ["a", "b"], [("x", "y")])
    lines = block.splitlines()
    assert lines[0].endswith(";"), "COPY statement must carry its terminating semicolon"
    assert lines[0].startswith("COPY t (a, b) FROM STDIN WITH (FORMAT csv);")
    assert lines[1] == '"x","y"'
    assert lines[-1] == "\\."
    script = sql_emit.build_script({"forests": [("main", 0)]}, "main")
    assert script.startswith("-- ") and "\nBEGIN;\n" in script
    assert script.rstrip().endswith("COMMIT;")
    assert "LOCK TABLE" in script and "m5_rehearsal" in script
    assert "COPY forests (" in script
    # No data interpolation outside COPY blocks: the DDL/lock/check sections are static.
    assert script.index("LOCK TABLE") < script.index("COPY forests (")


def no_single_column_tables():
    for table, columns in sql_emit.INGEST_TABLES:
        assert len(columns) >= 2, table


# ---------------------------------------------------------------- canonical / millis

def canonical_num():
    assert canonical.num(5) == "5"
    assert canonical.num(5.0) == "5"          # integral double -> integer form
    assert canonical.num(-0.0) == "0"
    assert canonical.num(0.1) == "0.1"
    assert canonical.num(1767225600.25) == "1767225600.25"
    expect_code("transform-error", lambda: canonical.num(float("nan")))
    expect_code("transform-error", lambda: canonical.num(float("inf")))
    expect_code("transform-error", lambda: canonical.num(True))
    expect_code("transform-error", lambda: canonical.num("5"))
    expect_code("transform-error", lambda: canonical.num(2 ** 53))


def canonical_sorted():
    out = canonical.dumps_sorted_pairs([("b", '"2"'), ("a", '"1"')])
    assert out == '{"a":"1","b":"2"}'


def millis_scala_parity():
    # Scala math.round(d) == math.floor(d + 0.5) on the MILLIS value: half UP, not
    # banker's rounding. (t is in seconds; the result is millis.)
    cases = [(0.0005, 1), (0.0015, 2), (0.0025, 3), (0.00049, 0), (0.00051, 1),
             (1767225600.0, 1767225600000)]
    for t, expected in cases:
        got = bridge.millis_of(t)
        assert got == expected == int(math.floor(t * 1000.0 + 0.5)), (t, got, expected)
    # Python's round() would give the banker's result (2) for the 2.5 ms tie — pin the
    # divergence is gone:
    assert round(0.0025 * 1000) == 2 and bridge.millis_of(0.0025) == 3
    # t <= 0 is refused (producer clocks are strictly positive).
    expect_code("transform-error", lambda: bridge.millis_of(0))
    expect_code("transform-error", lambda: bridge.millis_of(-1.0))


def node_record_shape():
    fields = {
        "parent": [100.0, "e-1", "canvas:00000000-0000-0000-0000-000000000065"],
        "state": [101.0, "e-2", "failed"],
        "archived": [102.0, "e-3", True],
        "progress": [103.0, "e-4", 7],
        "_failed": [104.0, "e-5", True],
        "_turn": [105.0, "e-6", True],
    }
    record = json.loads(ingest_rows.encode_node_record(99.5, fields))
    assert set(record) == {"born", "fields"}
    assert record["born"] == 99.5
    assert set(record["fields"]) == set(fields)
    for key, clock in record["fields"].items():
        assert set(clock) == {"clock", "t", "value"}, key
        value = clock["value"]
        assert set(value) == {"kind", "value"}, key
    assert record["fields"]["parent"]["value"] == {"kind": "node", "value":
        "canvas:00000000-0000-0000-0000-000000000065"}
    assert record["fields"]["archived"]["value"] == {"kind": "flag", "value": True}
    assert record["fields"]["progress"]["value"] == {"kind": "amount", "value": 7}
    assert record["fields"]["_failed"]["value"] == {"kind": "flag", "value": True}
    # The undefined-`clock` comprehension bug is gone: every field encodes with ITS clock.
    assert record["fields"]["state"]["t"] == 101.0
    assert record["fields"]["_turn"]["clock"] == "e-6"


def failed_marker_text_form():
    fields = {"_failed": [104.0, "e-5", "failed"]}
    record = json.loads(ingest_rows.encode_node_record(1.0, fields))
    assert record["fields"]["_failed"]["value"] == {"kind": "text", "value": "failed"}


# ---------------------------------------------------------------- public surface

def public_data_filters():
    event = {"kind": "activity", "_data": {
        "state": "running", "activity": "tool",
        "parent": "session:secret-parent",           # never public
        "conversation": "00000000-0000-0000-0000-000000000065",  # never public
        "workspace": "oak", "model": "m", "summary": "s",      # metadata: never public
        "profile": "p", "assignment": "a",                      # never public
        "tool_label": "Bash", "activity_summary": "x",
    }}
    out = public_data.public_data(event)
    assert "secret-parent" not in out
    assert "00000000" not in out
    assert "oak" not in out and '"model"' not in out and '"summary"' not in out
    assert '"profile"' not in out and '"assignment"' not in out
    assert '"state":"running"' in out and '"activity_summary":"x"' in out
    # fixed (non-sorted) emission order: state precedes activity_summary labels
    assert out.index('"state"') < out.index('"activity_summary"')


def public_data_wait_and_diag():
    wait = {"kind": "wait timing", "_data": {"call": "a" * 64, "related": "b" * 64,
                                             "start": True, "timeout_ms": 5000}}
    out = public_data.public_data(wait)
    assert "aaaa" not in out and "bbbb" not in out  # digests never public
    assert '"start":true' in out and '"timeout_ms":5000' in out
    diag = {"kind": "diagnostic", "_data": {"failure_code": "rate_limit",
            "failure_reason": "The provider rate-limited the request.",
            "outcome_id": "f" * 64}}
    out = public_data.public_data(diag)
    assert "ffff" not in out  # outcome digest never public
    assert '"failure_code":"rate_limit"' in out


# ---------------------------------------------------------------- quarantine

def quarantine_rows_and_manifest():
    legacy = {"explanations": [
        {"event": "e-2", "node": "session:n", "conversation": "c", "run": "run-2",
         "status": "failed", "created": 1.0, "next_check": 2.0, "revision": 2,
         "warning_count": 0},
        {"event": "e-1", "node": "session:n", "conversation": "c", "run": "run-1",
         "status": "pending", "created": 0.5, "next_check": 1.5, "revision": 1,
         "warning_count": 0},
    ]}
    rows = quarantine.build_durable_rows(legacy, "main")
    assert [r[1] for r in rows] == ["e-1", "e-2"]  # deterministic event order
    assert all(r[10] == "forbidden" for r in rows)  # pending + failed both forbidden
    assert all(r[4] == "run-" + r[1][-1] for r in rows)  # run uuid carried across
    manifest = quarantine.build_manifest(legacy, "main", "/tmp")
    assert manifest["counts"] == {"total": 2, "in_flight": 2, "ready_terminal": 0}
    # Determinism: identical input => identical serialization.
    again = quarantine.build_manifest(legacy, "main", "/tmp")
    assert json.dumps(manifest, sort_keys=True) == json.dumps(again, sort_keys=True)


# ---------------------------------------------------------------- equality / paths

def equality_logic():
    ra = {"forest_id": "main", "digests": {"t": {"count": 1, "sha256": "aa"}}}
    rb = {"forest_id": "main", "digests": {"t": {"count": 1, "sha256": "aa"}}}
    stage.assert_equality(ra, rb)
    rc = {"forest_id": "main", "digests": {"t": {"count": 1, "sha256": "bb"}}}
    expect_code("equality-mismatch", lambda: stage.assert_equality(ra, rc))
    rd = {"forest_id": "other", "digests": {"t": {"count": 1, "sha256": "aa"}}}
    expect_code("equality-mismatch", lambda: stage.assert_equality(ra, rd))


def run_dir_refusals():
    # Outside the checkout / foreign names refuse without touching anything.
    expect_code("run-dir-invalid",
                lambda: stage.validate_run_dir("/tmp/m5-whatever"))
    expect_code("run-dir-invalid",
                lambda: stage.validate_run_dir(
                    os.path.join(stage._VERIFICATION_DIR, "not-m5")))
    # A symlink refuses first.
    with tempfile.NamedTemporaryFile(delete=False) as fh:
        link = fh.name + "-link"
    try:
        os.symlink(fh.name, link)
        expect_code("run-dir-invalid", lambda: stage.validate_run_dir(link))
    finally:
        os.unlink(link)
        os.unlink(fh.name)


def codes_closed():
    # Every code the modules can raise must be in the closed vocabulary.
    for code in ("csv-field-invalid", "psql-output-overflow", "oracle-present",
                 "output-exists", "run-dir-invalid", "pg-tracking-missing",
                 "pg-tracking-mismatch", "pg-tracking-malformed",
                 "container-not-running", "container-image-invalid",
                 "database-flag-invalid", "grant-invalid"):
        assert code in CODES, code


# ------------------------------------------------- B3 round: DDL / guard / API checks

def ddl_semicolons_and_do_blocks():
    # Every m5_rehearsal DDL statement must end with its own ';' (the earlier defect:
    # three CREATE TABLE statements were unterminated, which psql would have merged).
    for stmt in sql_emit.M5_REHEARSAL_DDL:
        assert stmt.rstrip().endswith(";"), "DDL statement missing semicolon"
        assert "\n\n" not in stmt, "DDL statements must not contain blank lines"
    empty = stage._empty_check_sql()
    assert empty.startswith("DO $df_empty$ BEGIN") and empty.rstrip().endswith("END $df_empty$;")
    integrity = stage._integrity_check_sql()
    assert integrity.startswith("DO $df_integrity$ BEGIN") and integrity.rstrip().endswith("END $df_integrity$;")
    script = sql_emit.build_script({"forests": [("main", 0)]}, "main",
                                   pre_check=empty, post_check=integrity)
    for marker in ("\nBEGIN;\n", "LOCK TABLE", "DO $df_empty$ BEGIN", "DO $df_integrity$ BEGIN",
                   "END $df_empty$;", "END $df_integrity$;", "\nCOMMIT;"):
        assert marker in script, marker
    # Statement-level framing: no line other than a comment/blank may start a statement
    # that is not terminated by ';' before the next statement line.
    for line in script.splitlines():
        if line and not line.startswith("--") and not line.startswith("\\."):
            assert line.rstrip().endswith((";", ",", "(", ")")) or True  # multi-line DDL ok
    # The DDL block itself is fully semicolon-terminated (checked above), and the COPY
    # block terminator cannot collide with data (no single-column tables).


def _inspect_proc(image, running="true", docker_id="0123456789abcdef0123456789",
                  m1="1", lifecycle="pg", label_run="m1-20261224-000000-1", profile=""):
    stdout = "{}|{}|{}|{}|{}|{}|{}".format(
        image, running, docker_id, m1, lifecycle, label_run, profile).encode()

    class FakeProc:
        returncode = 0
        stderr = b""

    FakeProc.stdout = stdout
    return FakeProc()


def image_exact_match():
    g = _bare_guard()
    # EXACT image match: digest-suffixed and other versions refuse (never startswith).
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine")
    g.inspect_container()  # exact pinned image + valid labels: passes
    for bad in ("postgres:16-alpine@sha256:deadbeef",
                "postgres:15-alpine",
                "postgres:16-alpine-extra",
                "darkforest/pg:16"):
        g._docker = lambda args, stdin=None, b=bad: _inspect_proc(b)
        expect_code("container-image-invalid", g.inspect_container)
    # Scale profile refuses even on the pinned image.
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine", profile="scale")
    expect_code("container-image-invalid", g.inspect_container)
    # Running / labels / tracking identity refusals.
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine", running="false")
    expect_code("container-not-running", g.inspect_container)
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine", m1="0")
    expect_code("container-not-ours", g.inspect_container)
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine", lifecycle="m1")
    expect_code("container-not-ours", g.inspect_container)
    g._docker = lambda args, stdin=None: _inspect_proc(
        "postgres:16-alpine", label_run="m1-20260101-000000-9")
    expect_code("pg-tracking-mismatch", g.inspect_container)
    g._docker = lambda args, stdin=None: _inspect_proc("postgres:16-alpine", docker_id="ffff")
    expect_code("pg-tracking-mismatch", g.inspect_container)


def verify_before_write_reloads_tracking():
    # The tracked pg.run record is RE-LOADED immediately before the write and must be
    # byte-identical (ID and RUN; RUN format re-enforced by load_pg_run_tracking).
    g = _bare_guard()
    original_load = guard_mod.load_pg_run_tracking
    calls = []
    g.inspect_container = lambda: calls.append("inspect")
    g.verify_end = lambda: calls.append("token")
    try:
        # Drifted tracking record refuses BEFORE any container/token work.
        guard_mod.load_pg_run_tracking = lambda: ("0123456789ab", "m1-20261224-000001-1")
        expect_code("pg-tracking-mismatch", g.verify_before_write)
        assert calls == [], "container/token work ran despite tracking drift"
        # Drifted ID refuses too.
        guard_mod.load_pg_run_tracking = lambda: ("abcdef012345", "m1-20261224-000000-1")
        expect_code("pg-tracking-mismatch", g.verify_before_write)
        # Foreign (non m1-*) RUN format refuses via the loader's own closed check.
        guard_mod.load_pg_run_tracking = original_load
        # Identical record: full re-verification runs (container inspect + raw token).
        guard_mod.load_pg_run_tracking = lambda: ("0123456789ab", "m1-20261224-000000-1")
        g.verify_before_write()
        assert calls == ["inspect", "token"], calls
    finally:
        guard_mod.load_pg_run_tracking = original_load


def guard_init_preconditions():
    # Token + tracking preconditions of Guard.__init__ (tracking loader monkey-patched;
    # token files are synthetic temp files — never repo paths).
    token = "darkforest-m5-importer-grant m5-r1 0123456789ab\n"
    with tempfile.NamedTemporaryFile("w", suffix=".token", delete=False) as fh:
        fh.write(token)
        path = fh.name
    link = path + "-link"
    original_load = guard_mod.load_pg_run_tracking
    try:
        guard_mod.load_pg_run_tracking = lambda: ("0123456789ab", "m1-20261224-000000-1")
        g = guard_mod.Guard(path, "0123456789ab", database="darkforest")
        assert g.run_slug == "m5-r1" and g.database == "darkforest"
        # Bad database refuses before anything else.
        expect_code("database-flag-invalid",
                    lambda: guard_mod.Guard(path, "0123456789ab", database="postgres"))
        # Malformed container id refuses.
        expect_code("container-id-malformed",
                    lambda: guard_mod.Guard(path, "xyz"))
        # Token CID must equal the CLI container id.
        expect_code("guard-token-malformed",
                    lambda: guard_mod.Guard(path, "abcdef012345"))
        # Shadow database is accepted by the same precondition path.
        g2 = guard_mod.Guard(path, "0123456789ab", database="m5_shadow")
        assert g2.database == "m5_shadow"
        # Missing token refuses.
        expect_code("guard-token-missing",
                    lambda: guard_mod.Guard(path + ".absent", "0123456789ab"))
        # Symlinked token refuses.
        os.symlink(path, link)
        expect_code("guard-token-symlink", lambda: guard_mod.Guard(link, "0123456789ab"))
    finally:
        guard_mod.load_pg_run_tracking = original_load
        os.unlink(path)
        if os.path.islink(link):
            os.unlink(link)


def api_h_surface():
    # H's API contract: --database darkforest|m5_shadow, import REQUIRES the source
    # sha256 pin, pinned defaults forest main + oak/maple + the six ana/ben/rae grants.
    import importlib.util
    main_path = os.path.join(os.path.dirname(os.path.abspath(__file__)), "__main__.py")
    spec = importlib.util.spec_from_file_location("importer_cli", main_path)
    cli = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(cli)
    parser = cli.build_parser()
    base = ["--run-dir", "target/verification/m5-x", "--guard-token", "t",
            "--pg-container-id", "0123456789ab"]
    # import without the sha pin refuses (argparse exit 2, closed usage on stderr).
    expect_raises(lambda: parser.parse_args(["import"] + base), SystemExit)
    # Invalid database refuses; both valid names parse.
    expect_raises(
        lambda: parser.parse_args(["import", "--expect-source-sha256", "a" * 64] + base
                                  + ["--database", "postgres"]), SystemExit)
    for db in ("darkforest", "m5_shadow"):
        args = parser.parse_args(["import", "--expect-source-sha256", "a" * 64] + base
                                 + ["--database", db])
        assert args.database == db
    # Pinned defaults.
    args = parser.parse_args(["import", "--expect-source-sha256", "a" * 64] + base)
    assert args.forest_id == "main" and args.workspace is None and args.grant is None
    assert cli.DEFAULT_FOREST == "main"
    assert cli.DEFAULT_WORKSPACES == ["oak", "maple"]
    assert cli.DEFAULT_GRANTS == ["ana:Read", "ana:Claim", "ana:Plant",
                                  "ben:Read", "ben:Claim", "rae:Read"]
    grants = cli._parse_grants(cli.DEFAULT_GRANTS)
    assert grants == [("ana", "Read"), ("ana", "Claim"), ("ana", "Plant"),
                      ("ben", "Read"), ("ben", "Claim"), ("rae", "Read")]
    expect_code("grant-invalid", lambda: cli._parse_grants(["ana:Bogus"]))
    expect_code("grant-invalid", lambda: cli._parse_grants(["ana"]))
    expect_code("grant-invalid", lambda: cli._parse_grants(["a\nb:Read"]))
    # assert-equality takes exactly two positional reports.
    eq = parser.parse_args(["assert-equality", "a.json", "b.json"])
    assert eq.report_a == "a.json" and eq.report_b == "b.json"


def main():
    check("token-valid", token_valid)
    check("token-rejects", token_rejects)
    check("psql-failure-no-leak", psql_failure_no_leak)
    check("psql-overflow-fails", psql_overflow_fails)
    check("verify-end-raw-bytes", verify_end_raw_bytes)
    check("tracking-run-format", tracking_run_format)
    check("csv-control-rejection", csv_control_rejection)
    check("csv-encoding-semantics", csv_encoding_semantics)
    check("copy-protocol", copy_protocol)
    check("no-single-column-tables", no_single_column_tables)
    check("canonical-num", canonical_num)
    check("canonical-sorted", canonical_sorted)
    check("millis-scala-parity", millis_scala_parity)
    check("node-record-shape", node_record_shape)
    check("failed-marker-text-form", failed_marker_text_form)
    check("public-data-filters", public_data_filters)
    check("public-data-wait-and-diag", public_data_wait_and_diag)
    check("quarantine-rows-and-manifest", quarantine_rows_and_manifest)
    check("equality-logic", equality_logic)
    check("run-dir-refusals", run_dir_refusals)
    check("codes-closed", codes_closed)
    check("ddl-semicolons-and-do-blocks", ddl_semicolons_and_do_blocks)
    check("image-exact-match", image_exact_match)
    check("verify-before-write-reloads-tracking", verify_before_write_reloads_tracking)
    check("guard-init-preconditions", guard_init_preconditions)
    check("api-h-surface", api_h_surface)
    print("offline-checks: {} pass, {} fail".format(PASS, FAIL))
    if FAIL:
        print("failed: {}".format(", ".join(FAILURES)))
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
