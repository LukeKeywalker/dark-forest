#!/usr/bin/env python3
"""tools/release/checkpoint.py — F10 explicit-finite-checkpoint state helper
(worker F; STATIC CORRECTION DRAFT under target/verification/m5-F10-draft1/).

NARROW SCOPE (deliberate):
  * Inputs are EVID-internal paths + runner-supplied narrow KEY=VALUE args
    ONLY. This module NEVER reads logs, env, config, credentials, or any
    private material; it never executes evidence content; it never touches
    the network, Docker, PG, or the daemon. (The ONLY reader of raw verb
    evidence content remains the existing approved tools/release/validate.py.)
  * Outputs are closed: SHA-256 hex seals, schema-validated narrow fields,
    closed problem ids on stderr (NEVER arbitrary names/values/inputs), and
    atomic no-clobber record files (exclusive temp creation; own cleanup).
  * The DEFAULT `./verify release` mode never invokes this module.

F10 CORRECTIONS over the F9 draft (review): strict per-slice top-level
schema (no extra keys); duplicate JSON keys refused; bool-as-int refused;
per-record stage+next enforcement; EXACT good statuses required (guards
ok/ok, aux=0, postlude=1, selftest=0, preflight=0, preserve exact, verb
rc/validate exactly "0" — no permissive nonzero/skipped); run_dir strictly
safe actual names; marker size+mtime_ns bindings; before/after candidate
differences must equal the recorded run_dir; preservation-record digest;
chronological chain; merged (non-duplicated) digest verification; bounded
walk with a REAL depth cap AND an entry-count cap; window split into
entry (total+gap) and final (total-only); summarize recomputes everything
before a 0 and never writes a successful summary on IO failure; no
tracebacks ever.

F11 CORRECTIONS over the F10 draft (review — launch blockers):
  * candidate-diff lookup used the un-suffixed hpaths key (guaranteed
    failure) — now "before_<verb>_sha256"/"after_<verb>_sha256".
  * cmd_verify_digests built the chronological list BACKWARDS ([rec2, rec1])
    — any continuation with a slice >= 2 always failed; now slice order
    [rec1, rec2].
  * extra_artifacts were recorded but NEVER recomputed; now a DETERMINISTIC
    key->path map (EVID->VERIF roots, strictly-validated verb run_dirs, the
    pinned closed 13 e2e cases) is enforced at write time AND recomputed at
    continuation entry AND end AND final; path components protected against
    symlinks/specials; no path hints from untrusted JSON.
  * the ACTUAL 55/55 selftest + 89/89 child narrow-JSON shapes are validated
    before issuing seals (slice 1/2, slice 3 final) and re-validated at
    summarize from fixed deterministic paths; closed problem ids only.
  * manifest pre==post digest equality is enforced in load_record (every
    reader), at write time, and in the final recheck.
  * prerequisites can never be "ok" by default: runner GUARD_* start
    "pending"; write-record status args are required; preserve values are
    checked at write time.

COMMANDS
  seal <checkpoint-file>                     print the file's SHA-256 seal
  fields <ckpt> --run-id ID --expect-slice N print validated narrow KEY=VALUE
  verify-prior <EVID> <SLICE>                digests + strict stage layout + claims
  verify-digests <EVID> <PREV_CKPT>          recomputed sealed digests (chain)
  window <chain-start-utc> <prev-end-utc>    ENTRY: total <= 2 h; gap <= 15 min
  window-total <chain-start-utc>             FINAL: total <= 2 h only
  xml-table <ROOT>                           laws XML overwrite table
  write-record --out ... [...]               build a closed JSON record atomically
  summarize <EVID> --slice-3 P --final-rc N  cumulative summary.json + meta.txt

EXIT CODES: 0 ok; 1 closed failure (problem id on stderr); 2 bad usage.
"""
import argparse
import datetime
import hashlib
import json
import os
import re
import sys

# --- closed constants (pinned; NEVER derived from evidence or inputs) --------------
LAWS_TREES = ["core/jvm", "core/js", "wire/jvm", "wire/js", "server",
              "memory", "postgres", "laws", "verification"]
LAWS_XML_COUNT = 115                      # validate.py enforces the exact set (M6 REAL-2: +4 suites)
WINDOW_TOTAL_S = 7200                    # 2 h for the whole chain
WINDOW_GAP_S = 900                       # 15 min max pause BETWEEN slices (entry only)
WALK_DEPTH_CAP = 64                      # REAL per-branch depth cap
WALK_ENTRY_CAP = 200000                  # entry-count cap (F8 evidence ~7629 entries)
# F11: pinned closed e2e case set (e2e/coverage.json v6, SHA-pinned source
# 2ac97462…; the validator enforces the same closed 13 incl. m6-real) — used
# ONLY to derive deterministic extra-artifact keys/paths. NEVER read from
# evidence.
E2E_CASES = ["access", "claim-lifetime", "claim-race", "demo", "guarded",
             "ingest", "legacy", "m2-stream-recovery", "m2-window", "m2-zoom",
             "m6-real", "plant", "stale-owner"]
ISO_Z = re.compile(r"^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}Z$")
HEX64 = re.compile(r"^[0-9a-f]{64}$")
RUN_ID_RE = re.compile(r"^m5-release-\d{8}T\d{6}Z-\d+$")
SAFE_NAME_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]*$")   # no "..", no "/"
CLOSED_STAGES = {1: "laws", 2: "e2e+reload", 3: "scale+migration+final"}
CLOSED_NEXT = {1: "e2e+reload", 2: "scale+migration+final"}
CLOSED_VERBS = {1: ["laws"], 2: ["e2e", "reload"], 3: ["scale", "migration"]}
ALL_VERBS = ["laws", "e2e", "reload", "scale", "migration"]
TOP_KEYS_12 = {"run_id", "chain_start_utc", "slice", "stage", "end_utc",
               "next_stage", "verbs", "evidence", "guards"}
TOP_KEYS_3 = {"run_id", "chain_start_utc", "slice", "stage", "end_utc",
              "verbs", "recheck", "selftest_rc", "agent_canvas_rc",
              "guards", "final_exit", "markers", "extra_artifacts"}
GUARD_STATES = ("ok", "failed", "pending")

def problem(pid):
    """Emit ONE closed problem id; NEVER any input/value/name content.
    F11: the closed grammar allows ONE closed ':<key>' suffix (used by the
    digest-mismatch ids); anything else degrades to 'internal'."""
    if not re.match(r"^[a-z0-9_-]+(:[a-z0-9_]+)?$", pid):
        pid = "internal"
    sys.stderr.write("checkpoint.py: problem:%s\n" % pid)

def fail(pid):
    problem(pid)
    sys.exit(1)

def is_int(x):
    """int but NOT bool (bool is an int subclass — refused explicitly)."""
    return isinstance(x, int) and not isinstance(x, bool)

def sha256_file(path):
    if not os.path.isfile(path) or os.path.islink(path):
        fail("digest-target-irregular")
    h = hashlib.sha256()
    try:
        with open(path, "rb") as f:
            for chunk in iter(lambda: f.read(1 << 20), b""):
                h.update(chunk)
    except OSError:
        fail("digest-target-unreadable")
    return h.hexdigest()

def regular(path):
    return os.path.isfile(path) and not os.path.islink(path)

def safe_name(x):
    return isinstance(x, str) and SAFE_NAME_RE.match(x) is not None and ".." not in x

def parse_z(s):
    if not isinstance(s, str) or not ISO_Z.match(s):
        fail("timestamp-format")
    try:
        return datetime.datetime.strptime(s, "%Y-%m-%dT%H:%M:%SZ").replace(
            tzinfo=datetime.timezone.utc)
    except ValueError:
        fail("timestamp-format")

# --- strict record loading (closed schema; duplicates/bools/extra keys refused) ----
def _pairs_no_dupes(pairs):
    seen = set()
    for k, _ in pairs:
        if k in seen:
            raise ValueError("duplicate-json-key")
        seen.add(k)
    return dict(pairs)

def load_record(path, want_slice=None, want_run_id=None):
    if not regular(path):
        fail("record-missing-or-irregular")
    try:
        with open(path, encoding="utf-8") as f:
            d = json.load(f, object_pairs_hook=_pairs_no_dupes)
    except ValueError:
        fail("record-json-dup-or-invalid")
    except (OSError, UnicodeDecodeError):
        fail("record-unreadable")
    if not isinstance(d, dict):
        fail("record-schema")
    sl = d.get("slice")
    if not is_int(sl) or sl not in (1, 2, 3):
        fail("record-slice")
    if want_slice is not None and sl != want_slice:
        fail("slice-mismatch")
    want_keys = TOP_KEYS_12 if sl in (1, 2) else TOP_KEYS_3
    if set(d.keys()) != want_keys:
        fail("record-schema-keys")
    if not isinstance(d["run_id"], str) or not RUN_ID_RE.match(d["run_id"]):
        fail("record-run-id")
    if want_run_id is not None and d["run_id"] != want_run_id:
        fail("run-id-mismatch")
    if d["stage"] != CLOSED_STAGES[sl]:
        fail("stage-closed")
    if sl in (1, 2):
        if d["next_stage"] != CLOSED_NEXT[sl]:
            fail("next-stage-closed")
    start = parse_z(d["chain_start_utc"])
    end = parse_z(d["end_utc"])
    if end < start:
        fail("chain-chronology")
    # verbs: schema shared; STATUSES enforced per slice (sealed slice-1/2
    # records are good-only; the slice-3 final record may record failure)
    v = d["verbs"]
    if not isinstance(v, dict) or sorted(v.keys()) != sorted(CLOSED_VERBS[sl]):
        fail("record-verb-set")
    for name in CLOSED_VERBS[sl]:
        rec = v[name]
        if not isinstance(rec, dict) or sorted(rec.keys()) != ["rc", "run_dir", "validate"]:
            fail("record-verb-schema")
        if not isinstance(rec["rc"], str) or not isinstance(rec["validate"], str) \
                or not isinstance(rec["run_dir"], str):
            fail("record-verb-schema")
    g = d["guards"]
    if not isinstance(g, dict) or sorted(g.keys()) != ["aux_failed", "post", "postlude_ok", "pre"]:
        # F12 FIX (harness-found): the expected literal was NOT in sorted
        # order ("post" sorts BEFORE "postlude_ok" — prefix rule), so every
        # sealed record failed record-guards-schema at every continue. The
        # records were correct; the validator literal was wrong.
        fail("record-guards-schema")
    if g["pre"] not in GUARD_STATES or g["post"] not in GUARD_STATES:
        fail("record-guards-status")
    if not is_int(g["aux_failed"]) or not (0 <= g["aux_failed"] <= 1):
        fail("record-guards-aux")
    if not is_int(g["postlude_ok"]) or not (0 <= g["postlude_ok"] <= 1):
        fail("record-guards-postlude")
    if sl in (1, 2):
        # sealed checkpoint records: EXACT good statuses only
        for name in CLOSED_VERBS[sl]:
            rec = v[name]
            if rec["rc"] != "0" or rec["validate"] != "0":
                fail("record-verb-status")
            rd = rec["run_dir"]
            if name == "laws":
                if rd != "none":
                    fail("record-run-dir")
            else:
                if rd == "none" or "," in rd or not safe_name(rd):
                    fail("record-run-dir")
        if g["pre"] != "ok" or g["post"] != "ok":
            fail("record-guards-status")
        if g["aux_failed"] != 0:
            fail("record-guards-aux")
        if g["postlude_ok"] != 1:
            fail("record-guards-postlude")
    if sl in (1, 2):
        ev = d["evidence"]
        if not isinstance(ev, dict):
            fail("record-evidence")
        verbs = CLOSED_VERBS[sl]
        need = {"manifest_pre_sha256", "manifest_post_sha256",
                "validate_selftest_json_sha256", "preflight_child_json_sha256",
                "preserve", "prior_checkpoint_sha256", "selftest_rc",
                "agent_canvas_rc", "extra_artifacts"}
        if sl == 1:
            need |= {"laws_xml_table_sha256", "laws_xml_count",
                     "prior_preservation_sha256"}
        for verb in verbs:
            need |= {"validate_%s_json_sha256" % verb, "before_%s_sha256" % verb,
                     "after_%s_sha256" % verb, "marker_%s" % verb}
        if set(ev.keys()) != need:
            fail("record-evidence-keys")
        for k, val in ev.items():
            if k.endswith("_sha256") or k.endswith("_json_sha256"):
                if k == "prior_checkpoint_sha256" and sl == 1:
                    if val is not None:
                        fail("record-evidence-prior-ckpt")
                    continue
                if not isinstance(val, str) or not HEX64.match(val):
                    fail("record-evidence-format")
            elif k.startswith("marker_"):
                if not isinstance(val, dict) or sorted(val.keys()) != ["mtime_ns", "size"]:
                    fail("record-marker-schema")
                if not is_int(val["size"]) or val["size"] != 0:
                    fail("record-marker-size")
                if not is_int(val["mtime_ns"]) or val["mtime_ns"] < 0:
                    fail("record-marker-mtime")
            elif k == "preserve":
                want = "ok" if sl == 1 else "skipped-chain-one-shot"
                if val != want:
                    fail("record-preserve")
            elif k == "laws_xml_count":
                if not is_int(val) or val != LAWS_XML_COUNT:
                    fail("record-xml-count")
            elif k in ("selftest_rc", "agent_canvas_rc"):
                if not is_int(val) or val != 0:
                    fail("record-status-rc")
            elif k == "prior_preservation_sha256":
                if not isinstance(val, str) or not HEX64.match(val):
                    fail("record-evidence-format")
            elif k == "extra_artifacts":
                if not isinstance(val, dict) or not val:
                    fail("record-extra-empty")
                for ek, ev2 in val.items():
                    if not re.match(r"^[a-z0-9_]{1,64}$", ek):
                        fail("record-extra-key")
                    if not isinstance(ev2, str) or not HEX64.match(ev2):
                        fail("record-extra-format")
            else:
                fail("record-evidence-key")
        # F11: the source manifests must be IDENTICAL pre == post (drift is
        # refused at load time, for every reader of a sealed record).
        if ev["manifest_pre_sha256"] != ev["manifest_post_sha256"]:
            fail("manifest-pre-post-drift")
        if sl == 2 and ev["preserve"] != "skipped-chain-one-shot":
            fail("record-preserve")
    else:
        rc_re = d["recheck"]
        if not isinstance(rc_re, dict) or sorted(rc_re.keys()) != sorted(ALL_VERBS):
            fail("record-recheck")
        for val in rc_re.values():
            if not is_int(val) or not (0 <= val <= 255):
                fail("record-recheck-value")
        if not is_int(d["final_exit"]) or d["final_exit"] not in (0, 1):
            fail("record-final-exit")
        for k in ("selftest_rc", "agent_canvas_rc"):
            if not is_int(d[k]) or not (0 <= d[k] <= 255):
                fail("record-status-rc")
        mk = d["markers"]
        if not isinstance(mk, dict):
            fail("record-markers")
        # cross-field: a marker binding exists EXACTLY for verbs with rc == "0"
        for name, vrec in d["verbs"].items():
            if vrec["rc"] == "0":
                if name not in mk:
                    fail("record-marker-crossfield")
            else:
                if name in mk:
                    fail("record-marker-crossfield")
        for val in mk.values():
            if not isinstance(val, dict) or sorted(val.keys()) != ["mtime_ns", "size"]:
                fail("record-marker-schema")
            if not is_int(val["size"]) or val["size"] != 0:
                fail("record-marker-size")
            if not is_int(val["mtime_ns"]) or val["mtime_ns"] < 0:
                fail("record-marker-mtime")
        ex = d["extra_artifacts"]
        if not isinstance(ex, dict):
            fail("record-extra-schema")   # may be EMPTY only on failure paths
        for ek, ehash in ex.items():
            if not re.match(r"^[a-z0-9_]{1,64}$", ek):
                fail("record-extra-key")
            if not isinstance(ehash, str) or not HEX64.match(ehash):
                fail("record-extra-format")
        # failure tolerance for the FINAL record: verb rc/validate may record
        # the failure; PRIOR work (checkpoint-1/2) remains strict good-only.
        if d["final_exit"] != 0:
            for name, vrec in d["verbs"].items():
                ok_rc = vrec["rc"] == "0" or vrec["rc"] in ("skipped-after-failure",) \
                    or re.match(r"^\d+$", vrec["rc"])
                ok_val = vrec["validate"] in ("0", "child-failed", "not-run") \
                    or re.match(r"^\d+$", vrec["validate"])
                if not ok_rc or not ok_val:
                    fail("record-verb-failure-shape")
                rd = vrec["run_dir"]
                if rd != "none" and ("," in rd or not all(
                        safe_name(x) for x in rd.split(","))):
                    fail("record-run-dir")
            g = d["guards"]
            if g["pre"] not in GUARD_STATES or g["post"] not in GUARD_STATES:
                fail("record-guards-status")
        else:
            # final_exit == 0: EXACT good statuses required
            for name in CLOSED_VERBS[3]:
                if d["verbs"][name]["rc"] != "0" or d["verbs"][name]["validate"] != "0":
                    fail("record-verb-status")
                if not safe_name(d["verbs"][name]["run_dir"]):
                    fail("record-run-dir")
            if d["guards"]["pre"] != "ok" or d["guards"]["post"] != "ok":
                fail("record-guards-status")
            if d["guards"]["aux_failed"] != 0 or d["guards"]["postlude_ok"] != 1:
                fail("record-guards-status")
            if d["selftest_rc"] != 0 or d["agent_canvas_rc"] != 0:
                fail("record-status-rc")
            for verb in ALL_VERBS:
                if rc_re[verb] != 0:
                    fail("record-recheck-status")
            if not d["extra_artifacts"]:
                fail("record-extra-empty")
    return d

def chronological(recs):
    """recs: list of loaded records in slice order; chain start equal,
    end times monotonically non-decreasing."""
    if not recs:
        return
    start0 = recs[0]["chain_start_utc"]
    last_end = None
    for r in recs:
        if r["chain_start_utc"] != start0:
            fail("chain-chronology")
        e = parse_z(r["end_utc"])
        if last_end is not None and e < last_end:
            fail("chain-chronology")
        last_end = e

# --- F11: DETERMINISTIC extras map + status-JSON shape validation -------------
# Roots: EVID (evid) -> VERIF (evid's parent). Verb run_dirs come ONLY from
# strictly-validated record fields; e2e case names from the pinned closed set.
# NO path hints from untrusted JSON; closed problem ids only.
def _case_key(case):
    return case.replace("-", "_")

def _under_verif(verif, path):
    """Every component between verif and path must be a REAL dir (never a
    symlink/special); the final path must be a regular non-symlink file."""
    rel = os.path.relpath(path, verif)
    if os.path.isabs(rel) or rel == ".." or rel.startswith(".." + os.sep):
        fail("extra-path-component")
    p = verif
    for part in rel.split(os.sep)[:-1]:
        p = os.path.join(p, part)
        if os.path.islink(p) or not os.path.isdir(p):
            fail("extra-path-component")
    if not regular(path):
        fail("extra-path-irregular")
    return path

def expected_extras(evid, rec):
    """DETERMINISTIC key->path map for a record's extra_artifacts."""
    verif = os.path.dirname(os.path.abspath(evid))
    verbs = rec["verbs"]
    out = {}
    sl = rec["slice"]
    if sl == 1:
        out["laws_stainless"] = os.path.join(verif, "stainless-report.txt")
        return out
    if sl == 2:
        rd = verbs["e2e"]["run_dir"]
        out["e2e_meta"] = os.path.join(verif, rd, "meta.json")
        out["e2e_cov"] = os.path.join(verif, rd, "coverage.json")
        for case in E2E_CASES:
            k = _case_key(case)
            out["e2e_junit_%s" % k] = os.path.join(
                verif, rd, "cases", case, "junit.xml")
            out["e2e_obs_%s" % k] = os.path.join(
                verif, rd, "cases", case, "observations.json")
        out["reload_summary"] = os.path.join(
            verif, "reload", verbs["reload"]["run_dir"], "summary.json")
        return out
    # slice 3: extras EXACTLY for verbs that ran (rc == "0"); may be empty
    if verbs["scale"]["rc"] == "0":
        out["scale_junit"] = os.path.join(
            verif, verbs["scale"]["run_dir"], "junit.xml")
    if verbs["migration"]["rc"] == "0":
        rd = verbs["migration"]["run_dir"]
        out["migration_summary"] = os.path.join(verif, rd, "summary.json")
        out["migration_phases_rc"] = os.path.join(verif, rd, "phases.rc")
        out["migration_manifest_pre"] = os.path.join(
            verif, rd, "manifest-pre.sha256")
        out["migration_manifest_post"] = os.path.join(
            verif, rd, "manifest-post.sha256")
    return out

def extras_of(rec):
    return rec["extra_artifacts"] if rec["slice"] == 3 \
        else rec["evidence"]["extra_artifacts"]

def recompute_extras(evid, rec):
    """Recompute EVERY extra digest; the recorded key set must equal the
    deterministic map EXACTLY. Called at continuation entry AND end (via
    record_digests / verify-digests) and at FINAL (via summarize)."""
    exp = expected_extras(evid, rec)
    got = extras_of(rec)
    if not isinstance(got, dict) or set(got.keys()) != set(exp.keys()):
        fail("extra-key-set")
    verif = os.path.dirname(os.path.abspath(evid))
    for k in sorted(exp.keys()):
        path = _under_verif(verif, exp[k])
        if sha256_file(path) != got[k]:
            fail("extra-digest-mismatch:%s" % k)

CHILD_KEYS = {"discovered", "started", "tests_run", "passed", "failed",
              "errors", "skipped", "expected_failures",
              "unexpected_successes", "ids_digest_ok", "unique_ok",
              "groups_ok", "frozen_ok", "shape_ok", "disc_set_ok",
              "success_set_ok", "verdict"}
CHILD_FLAGS = ("ids_digest_ok", "unique_ok", "groups_ok", "frozen_ok",
               "shape_ok", "disc_set_ok", "success_set_ok")
SELFTEST_LABEL_RE = re.compile(
    r"^(laws|e2e|reload|scale|migration):(good-accepted|[a-z0-9_-]+-rejected)$")

def require_evid_file(evid, path, rel):
    """path must EXACTLY equal <evid>/<rel> (closed name; no traversal)."""
    exp = os.path.abspath(os.path.join(evid, rel))
    if not isinstance(path, str) or os.path.abspath(path) != exp:
        fail("status-json-path")
    if not regular(path):
        fail("status-json-irregular")
    return path

def _load_status_json(path, pid):
    try:
        with open(path, encoding="utf-8") as f:
            return json.load(f, object_pairs_hook=_pairs_no_dupes)
    except ValueError:
        fail(pid)
    except (OSError, UnicodeDecodeError):
        fail(pid + "-unreadable")

def validate_selftest_json(evid, sl, path):
    """EXACT 55/55 closed shape (validate.py selftest protocol); content is
    never echoed — closed problem ids only."""
    rel = "validate-selftest.json" if sl == 1 else \
        "validate-selftest-%d.json" % sl
    require_evid_file(evid, path, rel)
    d = _load_status_json(path, "selftest-json")
    if not isinstance(d, dict) or set(d.keys()) != {"selftest", "ok", "results"}:
        fail("selftest-json-schema")
    if d["selftest"] != "validate.py":
        fail("selftest-json-identity")
    if d["ok"] is not True:
        fail("selftest-json-not-ok")
    res = d["results"]
    if not isinstance(res, list) or len(res) != 55:
        fail("selftest-json-count")
    seen = set()
    for item in res:
        if not isinstance(item, dict) or set(item.keys()) != {"check", "ok"}:
            fail("selftest-json-item-schema")
        if item["ok"] is not True:
            fail("selftest-json-item-not-ok")
        if not isinstance(item["check"], str) \
                or not SELFTEST_LABEL_RE.match(item["check"]):
            fail("selftest-json-label")
        if item["check"] in seen:
            fail("selftest-json-label-dup")
        seen.add(item["check"])
    verbs = {x.split(":", 1)[0] for x in seen}
    if verbs != {"laws", "e2e", "reload", "scale", "migration"}:
        fail("selftest-json-verb-coverage")

def validate_child_json(evid, sl, path):
    """EXACT 89/89 counts + 7 flags + verdict closed shape (agent-canvas
    preflight child protocol); content is never echoed."""
    rel = "log/agent-canvas-child.json" if sl == 1 else \
        "preflight-%d/log/agent-canvas-child.json" % sl
    require_evid_file(evid, path, rel)
    d = _load_status_json(path, "child-json")
    if not isinstance(d, dict) or set(d.keys()) != CHILD_KEYS:
        fail("child-json-schema")
    for k in ("discovered", "started", "tests_run", "passed"):
        if not is_int(d[k]) or d[k] != 89:
            fail("child-json-counts")
    for k in ("failed", "errors", "skipped", "expected_failures",
              "unexpected_successes"):
        if not is_int(d[k]) or d[k] != 0:
            fail("child-json-zeros")
    for k in CHILD_FLAGS:
        if d[k] is not True:
            fail("child-json-flags")
    if d["verdict"] != "ok":
        fail("child-json-verdict")

# --- bounded walk: REAL depth cap + entry-count cap; closed ids only ---------------
def walk_no_symlinks(root):
    entries = 0
    stack = [(root, 0)]
    while stack:
        p, depth = stack.pop()
        entries += 1
        if entries > WALK_ENTRY_CAP:
            fail("walk-entry-cap")
        if depth > WALK_DEPTH_CAP:
            fail("walk-depth")
        if os.path.islink(p):
            fail("symlink-in-evid")
        try:
            st = os.lstat(p)
        except OSError:
            fail("walk-unreadable")
        if os.path.isdir(p):
            try:
                kids = os.listdir(p)
            except OSError:
                fail("walk-unreadable")
            for c in kids:
                stack.append((os.path.join(p, c), depth + 1))
        elif not os.path.isfile(p):
            fail("special-in-evid")

# --- merged digest verification (ONE implementation; no duplication) ---------------
def record_digests(evid, rec):
    """Recompute EVERY digest/stat binding recorded in ONE slice-1/2 record."""
    sl = rec["slice"]
    ev = rec["evidence"]
    def expect(path, digest, key):
        if not regular(path):
            fail("digest-target-missing")
        if sha256_file(path) != digest:
            fail("digest-mismatch:%s" % key)
    expect(os.path.join(evid, "manifest-pre.sha256"),
           ev["manifest_pre_sha256"], "manifest_pre")
    pm = "manifest-post.sha256" if sl == 1 else "manifest-post-%d.sha256" % sl
    expect(os.path.join(evid, pm), ev["manifest_post_sha256"], "manifest_post")
    # before/after differences must equal the recorded run_dir (candidates)
    for verb in CLOSED_VERBS[sl]:
        expect(os.path.join(evid, "validate-%s.json" % verb),
               ev["validate_%s_json_sha256" % verb], "validate_json")
        bp = os.path.join(evid, "before-%s.txt" % verb)
        ap = os.path.join(evid, "after-%s.txt" % verb)
        if not regular(bp) or not regular(ap):
            fail("digest-target-missing")
        if sha256_file(bp) != ev["before_%s_sha256" % verb]:
            fail("digest-mismatch:before")
        if sha256_file(ap) != ev["after_%s_sha256" % verb]:
            fail("digest-mismatch:after")
        before = sorted(x for x in open(bp, encoding="utf-8").read().splitlines() if x)
        after = sorted(x for x in open(ap, encoding="utf-8").read().splitlines() if x)
        if any(not safe_name(x) for x in before + after):
            fail("candidate-name")
        diff = sorted(set(after) - set(before))
        rd = rec["verbs"][verb]["run_dir"]
        want = [] if rd == "none" else sorted(rd.split(","))
        if diff != want:
            fail("candidate-difference")
        # marker binding: size + mtime_ns
        marker = os.path.join(evid, "marker-%s" % verb)
        if not regular(marker):
            fail("marker-missing")
        st = os.lstat(marker)
        binding = ev["marker_%s" % verb]
        if st.st_size != binding["size"] or st.st_mtime_ns != binding["mtime_ns"]:
            fail("marker-binding")
    st_suffix = "" if sl == 1 else "-%d" % sl
    expect(os.path.join(evid, "validate-selftest%s.json" % st_suffix),
           ev["validate_selftest_json_sha256"], "selftest_json")
    pf = evid if sl == 1 else os.path.join(evid, "preflight-%d" % sl)
    expect(os.path.join(pf, "log", "agent-canvas-child.json"),
           ev["preflight_child_json_sha256"], "preflight_json")
    if sl == 1:
        expect(os.path.join(evid, "prior", "preservation.txt"),
               ev["prior_preservation_sha256"], "preservation")
        count, table = xml_table(root_of(evid))
        if count != ev["laws_xml_count"] or table != ev["laws_xml_table_sha256"]:
            fail("digest-mismatch:laws_xml_table")
    # F11: recompute EVERY extra digest (deterministic map; entry AND end).
    recompute_extras(evid, rec)
    return

def root_of(evid):
    """EVID = <root>/target/verification/<basename> -> <root> (no resolution)."""
    p = os.path.abspath(evid)
    parts = p.split(os.sep)
    root = os.sep.join(parts[:-3])
    if not root or os.path.basename(p) in ("", ".", ".."):
        fail("evid-root-derivation")
    return root

def cmd_verify_digests(args):
    evid, prev = args.evid, args.prev_ckpt
    if not os.path.isdir(evid) or os.path.islink(evid):
        fail("evid-irregular")
    rec = load_record(prev)
    if rec["slice"] not in (1, 2):
        fail("verify-digests-slice")
    recs = []
    if rec["slice"] >= 2:
        pc = rec["evidence"]["prior_checkpoint_sha256"]
        if not isinstance(pc, str) or not HEX64.match(pc):
            fail("record-evidence-prior-ckpt")
        p1 = os.path.join(evid, "checkpoint-1.json")
        if sha256_file(p1) != pc:
            fail("digest-mismatch:checkpoint_1")
        rec1 = load_record(p1, want_slice=1, want_run_id=rec["run_id"])
        # F10 defect fix: records must be in SLICE ORDER [rec1, rec2] for the
        # chronological check (the F10 draft checked [rec2, rec1] — backwards,
        # so any continuation with slice >= 2 ALWAYS failed).
        recs = [rec1, rec]
    else:
        recs = [rec]
    chronological(recs)
    for r in recs:
        record_digests(evid, r)
    return 0

# --- verify-prior: digests + strict stage layout + claims --------------------------
def cmd_verify_prior(args):
    evid, sl = args.evid, args.slice
    if not os.path.isdir(evid) or os.path.islink(evid):
        fail("evid-irregular")
    if sl not in (2, 3):
        fail("verify-prior-slice")
    walk_no_symlinks(evid)
    entries = set(os.listdir(evid))
    base_allowed = {
        "log", "prior", "selftest", "progress.json", "manifest-pre.sha256",
        "manifest-post.sha256", "checkpoint-1.json",
        "marker-laws", "validate-laws.json", "before-laws.txt", "after-laws.txt",
        "validate-selftest.json",
    }
    base_required = set(base_allowed)
    if sl == 2:
        # BEFORE the slice-2 claim: NO claims/, NO slice-2/3 artifacts.
        # F12 FIX (harness-found): the claims check MUST precede the
        # extra-entry loop — "claims" is not in base_allowed, so the loop
        # used to fire layout-extra-entry first, making the dedicated
        # layout-claims-pre-exist id unreachable dead code.
        if "claims" in entries:
            fail("layout-claims-pre-exist")
        for name in entries:
            if name not in base_allowed:
                fail("layout-extra-entry")
        for name in base_required:
            if name not in entries:
                fail("layout-missing-entry")
    else:
        allowed2 = base_allowed | {
            "checkpoint-2.json", "claims",
            "marker-e2e", "marker-reload", "validate-e2e.json", "validate-reload.json",
            "before-e2e.txt", "after-e2e.txt", "before-reload.txt", "after-reload.txt",
            "manifest-post-2.sha256", "validate-selftest-2.json", "selftest-2", "preflight-2",
            "manifest-entry-2.sha256", "validate-entry-2-laws.json",
            # slice-3 artifacts written AFTER the slice-3 claim (may or may not
            # exist at entry; anything present must be one of these):
            "manifest-entry-3.sha256", "manifest-post-3.sha256",
            "validate-selftest-3.json", "selftest-3", "preflight-3",
            "validate-entry-3-laws.json", "validate-entry-3-e2e.json",
            "validate-entry-3-reload.json",
            "validate-recheck-laws.json", "validate-recheck-e2e.json",
            "validate-recheck-reload.json", "validate-recheck-scale.json",
            "validate-recheck-migration.json", "slice-3.json",
            "summary.json", "meta.txt",
        }
        required2 = base_allowed | {
            "checkpoint-2.json", "claims",
            "marker-e2e", "marker-reload", "validate-e2e.json", "validate-reload.json",
            "before-e2e.txt", "after-e2e.txt", "before-reload.txt", "after-reload.txt",
            "manifest-post-2.sha256", "validate-selftest-2.json", "selftest-2", "preflight-2",
            "manifest-entry-2.sha256", "validate-entry-2-laws.json",
        }
        for name in entries:
            if name not in allowed2:
                fail("layout-extra-entry")
        for name in required2:
            if name not in entries:
                fail("layout-missing-entry")
        # claims: EXACTLY {continue-2}, well-formed regular dirs, no symlinks
        claims_dir = os.path.join(evid, "claims")
        if not os.path.isdir(claims_dir) or os.path.islink(claims_dir):
            fail("layout-claims-irregular")
        claim_entries = set(os.listdir(claims_dir))
        if claim_entries != {"continue-2"}:
            fail("layout-claims-malformed")
        for c in ("continue-2",):
            cp = os.path.join(claims_dir, c)
            if not os.path.isdir(cp) or os.path.islink(cp):
                fail("layout-claim-irregular")
        # stale slice-3 artifacts must NOT pre-exist at entry (pre-claim)
        for stale in ("manifest-entry-3.sha256", "manifest-post-3.sha256",
                      "validate-selftest-3.json", "selftest-3", "preflight-3",
                      "validate-entry-3-laws.json", "validate-entry-3-e2e.json",
                      "validate-entry-3-reload.json", "slice-3.json",
                      "summary.json", "meta.txt"):
            if stale in entries:
                fail("layout-stale-slice3")
        for f in ("validate-recheck-laws.json", "validate-recheck-e2e.json",
                  "validate-recheck-reload.json", "validate-recheck-scale.json",
                  "validate-recheck-migration.json"):
            if f in entries:
                fail("layout-stale-slice3")
    prev = os.path.join(evid, "checkpoint-%d.json" % (sl - 1))
    return cmd_verify_digests(argparse.Namespace(evid=evid, prev_ckpt=prev))

# --- windows ------------------------------------------------------------------------
def cmd_window(args):
    now = datetime.datetime.now(datetime.timezone.utc)
    start = parse_z(args.chain_start)
    prev_end = parse_z(args.prev_end)
    if prev_end > now or start > prev_end:
        fail("window-future")
    if (now - start).total_seconds() > WINDOW_TOTAL_S:
        fail("window-total")
    if (now - prev_end).total_seconds() > WINDOW_GAP_S:
        fail("window-gap")
    print("window ok")
    return 0

def cmd_window_total(args):
    now = datetime.datetime.now(datetime.timezone.utc)
    start = parse_z(args.chain_start)
    if start > now:
        fail("window-future")
    if (now - start).total_seconds() > WINDOW_TOTAL_S:
        fail("window-total")
    print("window-total ok")
    return 0

# --- seal / fields -------------------------------------------------------------------
def cmd_seal(args):
    if not regular(args.file):
        fail("seal-target-irregular")
    print(sha256_file(args.file))
    return 0

def cmd_fields(args):
    d = load_record(args.file, want_slice=args.expect_slice, want_run_id=args.run_id)
    print("run_id=%s" % d["run_id"])
    print("chain_start_utc=%s" % d["chain_start_utc"])
    print("prev_end_utc=%s" % d["end_utc"])
    print("slice=%d" % d["slice"])
    print("stage=%s" % d["stage"])
    return 0

# --- laws XML overwrite table (validate.py's per-tree listing; content digests) -----
def xml_table(root):
    rows = []
    for tree in LAWS_TREES:
        d = os.path.join(root, tree, "target", "test-reports")
        if not os.path.isdir(d) or os.path.islink(d):
            fail("xml-tree-unreadable")
        for name in sorted(os.listdir(d)):
            if name.startswith("TEST-") and name.endswith(".xml"):
                p = os.path.join(d, name)
                if not regular(p):
                    fail("xml-file-irregular")
                rows.append("%s  %s/%s" % (sha256_file(p), tree, name))
    rows.sort(key=lambda r: r.split("  ", 1)[1])
    count = len(rows)
    if count != LAWS_XML_COUNT:
        fail("xml-count")
    table = hashlib.sha256("\n".join(rows).encode("utf-8")).hexdigest()
    return count, table

def cmd_xml_table(args):
    count, table = xml_table(args.root)
    print("%d %s" % (count, table))
    return 0

# --- write-record (closed JSON; exclusive temps; atomic no-clobber) ------------------
def _exclusive_write_json(path, payload):
    """Exclusive temp creation (O_CREAT|O_EXCL) + atomic no-clobber link."""
    tmp = "%s.tmp.%d" % (path, os.getpid())
    fd = os.open(tmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600)
    try:
        with os.fdopen(fd, "w", encoding="utf-8") as f:
            json.dump(payload, f, indent=2)
            f.write("\n")
        os.link(tmp, path)          # atomic no-clobber (fails if exists)
    finally:
        try:
            os.unlink(tmp)          # ONLY our own temp
        except OSError:
            pass

def cmd_write_record(args):
    sl = args.slice
    if sl not in (1, 2, 3):
        fail("record-slice")
    if os.path.exists(args.out) or os.path.islink(args.out):
        fail("record-preexists")
    start = parse_z(args.start)
    end = parse_z(args.end)
    if end < start:
        fail("chain-chronology")
    if args.guard_pre not in GUARD_STATES or args.guard_post not in GUARD_STATES:
        fail("record-guard-status")
    if not re.match(r"^\d+$", args.aux_failed) or int(args.aux_failed) > 1:
        fail("record-guards-aux")
    if not re.match(r"^\d+$", args.postlude_ok) or int(args.postlude_ok) > 1:
        fail("record-guards-postlude")
    if sl in (1, 2):
        if args.guard_pre != "ok" or args.guard_post != "ok":
            fail("record-guard-status")
        if args.aux_failed != "0" or args.postlude_ok != "1":
            fail("record-guards-status")
    rec = {
        "run_id": args.run_id,
        "chain_start_utc": args.start,
        "slice": sl,
        "stage": CLOSED_STAGES[sl],
        "end_utc": args.end,
    }
    if args.stage != CLOSED_STAGES[sl]:
        fail("record-stage-arg")
    # verbs (slice 1/2: EXACT good statuses; slice 3: failure-tolerant shape)
    verbs = {}
    hpaths = {}
    for spec in args.verb or []:
        parts = spec.split("=")
        if len(parts) != 4 or parts[0] not in CLOSED_VERBS[sl]:
            fail("record-verb-arg")
        rc, val, rd = parts[1], parts[2], parts[3]
        if sl in (1, 2):
            if rc != "0" or val != "0":
                fail("record-verb-status")
            if parts[0] == "laws":
                if rd != "none":
                    fail("record-run-dir")
            else:
                if rd == "none" or "," in rd or not safe_name(rd):
                    fail("record-run-dir")
        else:
            ok_rc = rc == "0" or rc in ("skipped-after-failure",) or re.match(r"^\d+$", rc)
            ok_val = val in ("0", "child-failed", "not-run") or re.match(r"^\d+$", val)
            if not ok_rc or not ok_val:
                fail("record-verb-failure-shape")
            if rd != "none" and ("," in rd or not all(safe_name(x) for x in rd.split(","))):
                fail("record-run-dir")
        verbs[parts[0]] = {"rc": rc, "validate": val, "run_dir": rd}
    if sorted(verbs.keys()) != sorted(CLOSED_VERBS[sl]):
        fail("record-verb-set")
    rec["verbs"] = verbs
    # marker bindings (size + mtime_ns; markers must be empty regular files)
    markers = {}
    for spec in args.marker or []:
        verb, _, path = spec.partition("=")
        if verb not in CLOSED_VERBS[sl] or not path:
            fail("record-marker-arg")
        if not regular(path):
            fail("marker-missing")
        st = os.lstat(path)
        if st.st_size != 0:
            fail("marker-size")
        markers[verb] = {"size": 0, "mtime_ns": st.st_mtime_ns}
    if sl == 3:
        # markers required EXACTLY for verbs that ran (rc == "0")
        for verb, vrec in verbs.items():
            if vrec["rc"] == "0" and verb not in markers:
                fail("record-marker-missing")
        for verb in list(markers.keys()):
            if verbs.get(verb, {}).get("rc") != "0":
                fail("record-marker-crossfield")
        rc_re = {}
        for spec in args.recheck or []:
            parts = spec.split("=")
            if len(parts) != 2 or parts[0] not in ALL_VERBS or not parts[1].isdigit():
                fail("record-recheck-arg")
            rc_re[parts[0]] = int(parts[1])
        if sorted(rc_re.keys()) != sorted(ALL_VERBS):
            fail("record-recheck-set")
        rec["recheck"] = rc_re
        if args.final_rc not in ("0", "1"):
            fail("record-final-rc")
        rec["final_exit"] = int(args.final_rc)
        if args.selftest_rc is None or not str(args.selftest_rc).isdigit() \
                or not (0 <= int(args.selftest_rc) <= 255):
            fail("record-status-rc")
        if args.agent_canvas_rc is None or not str(args.agent_canvas_rc).isdigit() \
                or not (0 <= int(args.agent_canvas_rc) <= 255):
            fail("record-status-rc")
        # F11: validate the ACTUAL 55/55 + 89/89 status JSON shapes BEFORE the
        # final record is issued (fixed closed names under EVID; no traversal).
        if args.selftest_json is None or args.preflight_json is None:
            fail("record-arg-missing")
        evid_w = os.path.dirname(os.path.abspath(args.out))
        validate_selftest_json(evid_w, 3, args.selftest_json)
        validate_child_json(evid_w, 3, args.preflight_json)
        if args.final_rc == "0":
            # a GREEN final record requires everything good
            if int(args.selftest_rc) != 0 or int(args.agent_canvas_rc) != 0:
                fail("record-status-rc")
            for verb in ALL_VERBS:
                if rc_re[verb] != 0:
                    fail("record-recheck-status")
            for verb, vrec in verbs.items():
                if vrec["rc"] != "0" or vrec["validate"] != "0":
                    fail("record-verb-status")
            if args.guard_pre != "ok" or args.guard_post != "ok" \
                    or args.aux_failed != "0" or args.postlude_ok != "1":
                fail("record-guard-status")
        rec["selftest_rc"] = int(args.selftest_rc)
        rec["agent_canvas_rc"] = int(args.agent_canvas_rc)
        rec["markers"] = markers
        extra = {}
        evid_w = os.path.dirname(os.path.abspath(args.out))
        exp = expected_extras(evid_w, rec)
        supplied = {}
        for spec in args.extra or []:
            key, _, path = spec.partition("=")
            if not re.match(r"^[a-z0-9_]{1,64}$", key) or not path:
                fail("record-extra-arg")
            if key in supplied:
                fail("record-extra-arg")
            supplied[key] = os.path.abspath(path)
        if set(supplied.keys()) != set(exp.keys()):
            fail("extra-key-set")
        for key in exp:
            if supplied[key] != os.path.abspath(exp[key]):
                fail("extra-path-mismatch")
        verif_w = os.path.dirname(evid_w)
        for key in sorted(exp.keys()):
            extra[key] = sha256_file(_under_verif(verif_w, exp[key]))
        rec["extra_artifacts"] = extra
    else:
        if not args.next_stage or args.next_stage != CLOSED_NEXT[sl]:
            fail("record-next-stage")
        # F12 FIX (harness-found): the validated next_stage MUST be recorded.
        # Slices 1/2 sealed schema (TOP_KEYS_12) requires it; the value was
        # validated from the runner but never stored, so EVERY slice-2
        # continue failed record-schema-keys. Launch-blocking; fixed here.
        rec["next_stage"] = args.next_stage
        for req in (args.selftest_json, args.preflight_json, args.preserve,
                    args.prior_ckpt):
            if req is None:
                fail("record-arg-missing")
        if sl == 1 and (args.prior_ckpt != "null" or not args.xml_table):
            fail("record-arg-missing")
        if sl == 2 and (args.prior_ckpt == "null" or args.xml_table):
            fail("record-arg-missing")
        if args.selftest_rc is None or not str(args.selftest_rc).isdigit() \
                or int(args.selftest_rc) != 0:
            fail("record-status-rc")
        if args.agent_canvas_rc is None or not str(args.agent_canvas_rc).isdigit() \
                or int(args.agent_canvas_rc) != 0:
            fail("record-status-rc")
        ev = {}
        for spec in args.hash or []:
            parts = spec.split("=", 1)
            if len(parts) != 2 or not re.match(r"^[a-z0-9_]+$", parts[0]):
                fail("record-hash-arg")
            ev[parts[0]] = sha256_file(parts[1])
            hpaths[parts[0]] = parts[1]
        # F11 extras: DETERMINISTIC expected map — supplied key/path pairs
        # must equal it EXACTLY; only the derived paths are hashed.
        evid_w = os.path.dirname(os.path.abspath(args.out))
        exp = expected_extras(evid_w, rec)
        supplied = {}
        for spec in args.extra or []:
            key, _, path = spec.partition("=")
            if not re.match(r"^[a-z0-9_]{1,64}$", key) or not path:
                fail("record-extra-arg")
            if key in supplied:
                fail("record-extra-arg")
            supplied[key] = os.path.abspath(path)
        if set(supplied.keys()) != set(exp.keys()):
            fail("extra-key-set")
        for key in exp:
            if supplied[key] != os.path.abspath(exp[key]):
                fail("extra-path-mismatch")
        extra = {}
        verif_w = os.path.dirname(evid_w)
        for key in sorted(exp.keys()):
            extra[key] = sha256_file(_under_verif(verif_w, exp[key]))
        if not extra:
            fail("record-extra-empty")
        ev["extra_artifacts"] = extra
        # F11: source manifests must be IDENTICAL pre == post at write time.
        if ev["manifest_pre_sha256"] != ev["manifest_post_sha256"]:
            fail("manifest-pre-post-drift")
        for verb in CLOSED_VERBS[sl]:
            if verb not in markers:
                fail("record-marker-missing")
            ev["marker_%s" % verb] = markers[verb]
        # before/after differences must equal the recorded run_dir
        # F11 candidate-diff fix: hpaths keys carry the _sha256 suffix
        # (the F10 draft looked up "before_<verb>" against stored
        # "before_<verb>_sha256" — guaranteed candidate-difference failure).
        for verb in CLOSED_VERBS[sl]:
            bp = hpaths.get("before_%s_sha256" % verb)
            ap = hpaths.get("after_%s_sha256" % verb)
            if not bp or not ap or not regular(bp) or not regular(ap):
                fail("candidate-difference")
            before = sorted(x for x in open(bp, encoding="utf-8").read().splitlines() if x)
            after = sorted(x for x in open(ap, encoding="utf-8").read().splitlines() if x)
            if any(not safe_name(x) for x in before + after):
                fail("candidate-name")
            diff = sorted(set(after) - set(before))
            rd = verbs[verb]["run_dir"]
            want = [] if rd == "none" else sorted(rd.split(","))
            if diff != want:
                fail("candidate-difference")
        if sl == 1:
            count, table = xml_table(args.xml_table)
            ev["laws_xml_table_sha256"] = table
            ev["laws_xml_count"] = count
            ev["prior_preservation_sha256"] = sha256_file(
                os.path.join(os.path.dirname(args.out), "prior", "preservation.txt"))
        evid_w = os.path.dirname(os.path.abspath(args.out))
        validate_selftest_json(evid_w, sl, args.selftest_json)
        validate_child_json(evid_w, sl, args.preflight_json)
        ev["validate_selftest_json_sha256"] = sha256_file(args.selftest_json)
        ev["selftest_rc"] = 0
        ev["preflight_child_json_sha256"] = sha256_file(args.preflight_json)
        ev["agent_canvas_rc"] = 0
        want_pres = "ok" if sl == 1 else "skipped-chain-one-shot"
        if args.preserve != want_pres:
            fail("record-preserve")
        ev["preserve"] = want_pres
        if args.prior_ckpt == "null":
            if sl != 1:
                fail("record-prior-ckpt")
            ev["prior_checkpoint_sha256"] = None
        else:
            if sl != 2:
                fail("record-prior-ckpt")
            ev["prior_checkpoint_sha256"] = sha256_file(args.prior_ckpt)
        rec["evidence"] = ev
    rec["guards"] = {
        "pre": args.guard_pre, "post": args.guard_post,
        "aux_failed": int(args.aux_failed), "postlude_ok": int(args.postlude_ok),
    }
    _exclusive_write_json(args.out, rec)
    return 0

# --- summarize (recompute ALL good before 0; never a successful summary on IO fail) --
def cmd_summarize(args):
    evid = args.evid
    recs = {}
    for sl in (1, 2):
        p = os.path.join(evid, "checkpoint-%d.json" % sl)
        recs[sl] = load_record(p, want_slice=sl)
    run_ids = {recs[1]["run_id"], recs[2]["run_id"]}
    s3_path = args.slice_3
    if os.path.basename(s3_path) != "slice-3.json" or \
            os.path.dirname(os.path.abspath(s3_path)) != os.path.abspath(evid):
        fail("summary-slice3-path")
    s3 = load_record(s3_path, want_slice=3)
    run_ids.add(s3["run_id"])
    if len(run_ids) != 1:
        fail("summary-run-id")
    run_id = run_ids.pop()
    chronological([recs[1], recs[2], s3])
    # verb coverage: exactly the five, each once
    seen = list(recs[1]["verbs"]) + list(recs[2]["verbs"]) + list(s3["verbs"])
    if sorted(seen) != sorted(ALL_VERBS):
        fail("summary-verb-coverage")
    final_rc = int(args.final_rc)          # F10 fix: int, never str-vs-int
    if final_rc != s3["final_exit"]:
        fail("summary-final-rc")
    # RECOMPUTE everything good before a 0; on a failed final ALSO re-verify
    # the prior sealed digests (prior work must be intact; a tampered prior
    # fails closed with NO summary written).
    for sl in (1, 2):
        record_digests(evid, recs[sl])
    pc = recs[2]["evidence"]["prior_checkpoint_sha256"]
    if sha256_file(os.path.join(evid, "checkpoint-1.json")) != pc:
        fail("digest-mismatch:checkpoint_1")
    # F11: shape-validate the ACTUAL status JSONs of EVERY slice (fixed
    # deterministic paths — no path hints from records) and recompute the
    # slice-3 extras (both the green AND the failed final path).
    for sl in (1, 2):
        st_suffix = "" if sl == 1 else "-%d" % sl
        validate_selftest_json(evid, sl, os.path.join(
            evid, "validate-selftest%s.json" % st_suffix))
        pf = evid if sl == 1 else os.path.join(evid, "preflight-%d" % sl)
        validate_child_json(evid, sl, os.path.join(
            pf, "log", "agent-canvas-child.json"))
    validate_selftest_json(evid, 3, os.path.join(
        evid, "validate-selftest-3.json"))
    validate_child_json(evid, 3, os.path.join(
        evid, "preflight-3", "log", "agent-canvas-child.json"))
    recompute_extras(evid, s3)
    if final_rc == 0:
        for verb in ALL_VERBS:
            if s3["recheck"][verb] != 0:
                fail("summary-recheck-not-zero")
    seals = {
        "slice-1": sha256_file(os.path.join(evid, "checkpoint-1.json")),
        "slice-2": sha256_file(os.path.join(evid, "checkpoint-2.json")),
    }
    verbs_out = {}
    for sl in (1, 2):
        for name, r in recs[sl]["verbs"].items():
            verbs_out[name] = dict(r, slice=sl)
    for name, r in s3["verbs"].items():
        verbs_out[name] = dict(r, slice=3)
    summary = {
        "run_id": run_id,
        "mode": "checkpointed-chain",
        "start_utc": recs[1]["chain_start_utc"],
        "end_utc": s3["end_utc"],
        "slices": 3,
        "seals": seals,
        "preserve_ok": recs[1]["evidence"]["preserve"] == "ok",
        "selftest_rcs": {"1": recs[1]["evidence"]["selftest_rc"],
                         "2": recs[2]["evidence"]["selftest_rc"],
                         "3": s3["selftest_rc"]},
        "agent_canvas_rcs": {"1": recs[1]["evidence"]["agent_canvas_rc"],
                             "2": recs[2]["evidence"]["agent_canvas_rc"],
                             "3": s3["agent_canvas_rc"]},
        "guard_pre": recs[1]["guards"]["pre"],
        "guard_post": s3["guards"]["post"],
        "verbs": verbs_out,
        "recheck": s3["recheck"],
        "aux_failed": s3["guards"]["aux_failed"],
        "postlude_ok": s3["guards"]["postlude_ok"],
        "final_exit": s3["final_exit"],
        "state": "final",
    }
    meta = "\n".join([
        "run_id=%s" % run_id,
        "mode=checkpointed-chain",
        "start=%s end=%s" % (summary["start_utc"], summary["end_utc"]),
        "slices=3 seals=%s" % json.dumps(seals, sort_keys=True),
        "verbs=%s" % " ".join("%s:%s" % (n, verbs_out[n]["rc"]) for n in ALL_VERBS),
        "validate=%s" % " ".join("%s:%s" % (n, verbs_out[n]["validate"]) for n in ALL_VERBS),
        "run_dirs=%s" % " ".join("%s:%s" % (n, verbs_out[n]["run_dir"]) for n in ALL_VERBS),
        "recheck=%s" % " ".join("%s:%d" % (n, s3["recheck"][n]) for n in ALL_VERBS),
        "selftest_rcs=%s" % json.dumps(summary["selftest_rcs"], sort_keys=True),
        "agent_canvas_rcs=%s" % json.dumps(summary["agent_canvas_rcs"], sort_keys=True),
        "guard_pre=%s guard_post=%s" % (summary["guard_pre"], summary["guard_post"]),
        "aux_failed=%d postlude_ok=%d final_exit=%d" % (
            summary["aux_failed"], summary["postlude_ok"], summary["final_exit"]),
        "evidence=%s" % evid,
        "",
    ])
    # postlude LAST: both files or none; exclusive temps; own cleanup only
    sp = os.path.join(evid, "summary.json")
    mp = os.path.join(evid, "meta.txt")
    for p in (sp, mp):
        if os.path.exists(p) or os.path.islink(p):
            fail("summary-preexists")
    stmp = "%s.tmp.%d" % (sp, os.getpid())
    mtmp = "%s.tmp.%d" % (mp, os.getpid())
    try:
        with os.fdopen(os.open(stmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600),
                       "w", encoding="utf-8") as f:
            json.dump(summary, f, indent=2)
            f.write("\n")
        with os.fdopen(os.open(mtmp, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600),
                       "w", encoding="utf-8") as f:
            f.write(meta)
        os.link(stmp, sp)
        os.link(mtmp, mp)
    except OSError:
        # NO successful summary on IO failure; remove ONLY our own temps/links
        for p in (stmp, mtmp, sp, mp):
            try:
                if os.path.islink(p) or os.path.isfile(p):
                    os.unlink(p)
            except OSError:
                pass
        fail("summary-io")
    finally:
        for p in (stmp, mtmp):
            try:
                os.unlink(p)
            except OSError:
                pass
    return 0

# --- CLI (closed usage errors; NEVER echo inputs; no tracebacks) ----------------------
class _ClosedAp(argparse.ArgumentParser):
    def error(self, message):
        problem("usage")
        sys.exit(2)

def main(argv):
    try:
        ap = _ClosedAp(add_help=True)
        sub = ap.add_subparsers(dest="cmd", required=True,
                                parser_class=_ClosedAp)
        p = sub.add_parser("seal"); p.add_argument("file"); p.set_defaults(fn=cmd_seal)
        p = sub.add_parser("fields")
        p.add_argument("file"); p.add_argument("--run-id", required=True)
        p.add_argument("--expect-slice", type=int, required=True)
        p.set_defaults(fn=cmd_fields)
        p = sub.add_parser("verify-prior")
        p.add_argument("evid"); p.add_argument("slice", type=int)
        p.set_defaults(fn=cmd_verify_prior)
        p = sub.add_parser("verify-digests")
        p.add_argument("evid"); p.add_argument("prev_ckpt")
        p.set_defaults(fn=cmd_verify_digests)
        p = sub.add_parser("window")
        p.add_argument("chain_start"); p.add_argument("prev_end")
        p.set_defaults(fn=cmd_window)
        p = sub.add_parser("window-total")
        p.add_argument("chain_start"); p.set_defaults(fn=cmd_window_total)
        p = sub.add_parser("xml-table"); p.add_argument("root"); p.set_defaults(fn=cmd_xml_table)
        p = sub.add_parser("write-record")
        p.add_argument("--out", required=True); p.add_argument("--run-id", required=True)
        p.add_argument("--slice", type=int, required=True)
        p.add_argument("--stage", required=True)
        p.add_argument("--start", required=True); p.add_argument("--end", required=True)
        p.add_argument("--next-stage"); p.add_argument("--verb", action="append")
        p.add_argument("--hash", action="append"); p.add_argument("--marker", action="append")
        p.add_argument("--extra", action="append")
        p.add_argument("--xml-table"); p.add_argument("--selftest-json")
        p.add_argument("--selftest-rc")
        p.add_argument("--preflight-json"); p.add_argument("--agent-canvas-rc")
        p.add_argument("--preserve"); p.add_argument("--prior-ckpt")
        p.add_argument("--recheck", action="append"); p.add_argument("--final-rc")
        p.add_argument("--guard-pre", required=True)
        p.add_argument("--guard-post", required=True)
        p.add_argument("--aux-failed", required=True)
        p.add_argument("--postlude-ok", required=True)
        p.set_defaults(fn=cmd_write_record)
        p = sub.add_parser("summarize")
        p.add_argument("evid")
        p.add_argument("--slice-3", required=True); p.add_argument("--final-rc", required=True)
        p.set_defaults(fn=cmd_summarize)
        args = ap.parse_args(argv)
        return args.fn(args) or 0
    except SystemExit:
        raise
    except Exception:
        problem("internal")
        return 1

if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
