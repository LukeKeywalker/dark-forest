#!/usr/bin/env python3
"""m6-compiler-diagnostics.py — location-only compiler diagnostic filter.

M6 opt-in foreground filter used by tools/engine/m4-slot.sh for fresh
M6-ui-* (browser-only fastLinkJS, --no-pg) and — REAL-2, ADDITIVE — fresh
M6-real-* slugs (any already-allowed task set, incl. --pg combined testOnly
tasks and compile) and — H2, ADDITIVE — ALL fresh M8-* slugs. It sits in the
SAME bounded foreground pipeline as the sbt child: sbt's combined stdout+stderr
is piped through this process, which

  (1) streams every input byte VERBATIM to the private run log (opened in
      exclusive-create 'xb' mode; write-only; the log is NEVER read back; no
      tee, no process substitution, no background work), and
  (2) publishes compiler-diagnostics.txt (exclusive-create 'x' mode)
      containing ONLY sanitized, allowlisted compiler source diagnostic
      HEADERS:

        <allowlisted source path>:LINE:COL[: CATEGORY]

      Supported header forms (after optional ANSI escape stripping):
        a) immediate:   [error] <path>/Foo.scala:12:5 ...
        b) Scala 3 sbt: [error] -- [E###] <Category>: <path>/Foo.scala:145:33 ----
        c) Scala 3 sbt: [error] -- Error: <path>:line:col ...
        d) Scala 3 sbt: [error] -- [E006] Not Found Error: <relative path>:...

      Two allowlist modes (selected by argument 3):

      * browser mode (M6-ui-*; EXACTLY the previous behaviour — 3 arguments):
        arg3 = the browser source dir; the path token must end exactly under
        <repo>/browser/src/main/scala/darkforest/browser/ with a single
        canonical *.scala basename present in that directory.

      * static-roots mode (REAL-2, M6-real-*; H2: ALL fresh M8-* slugs;
        arg3 = "static-roots", then 1 to 13 root arguments): every root must
        match the exact static shape
        <repo>/{server,core,wire,postgres,memory,browser}/src/{main,test}/scala
        (absolute, agreeing on one repo root, regular nonsymlink directory or
        absent — absent roots simply allow nothing). H2 ADDITION: at most ONE
        root may instead match the exact canonical M8 audit shape
        <repo>/tools/m8/audit/src/main/scala (same containment/symlink/
        regular-file rules), only for this purpose, and the total root bound
        rises from 12 to 13 (module roots remain bounded by 12). Known sources
        are the canonical regular nonsymlink *.scala files found under those
        roots (bounded by MAX_KNOWN_SOURCES; fail closed above the bound). A
        path token must resolve under the repo root to a known source.

      In BOTH modes the source file must exist, be a regular file, NOT be a
      symlink, and realpath-resolve under the repo root.

      CATEGORY is emitted ONLY via the strict fixed mapping
      E### -> canonical category name (CATEGORY_MAP), or the fixed bare
      set (BARE_CATEGORIES) for the codeless "-- Error:" form. Arbitrary
      title-case text after the location is NEVER emitted; nor are
      command lines, values, messages, snippets or any other text.
      Output is bounded (max diagnostics, max line length).

Failure of this filter (exit 2) can only ADD a failure to the parent slot run;
it never masks or alters the sbt/timeout rc.

Usage (browser mode):   python3 -B m6-compiler-diagnostics.py <log-out> <diag-out> <browser-src-dir>
Usage (static-roots):   python3 -B m6-compiler-diagnostics.py <log-out> <diag-out> static-roots <root>...
stdin is the combined sbt output stream.
"""
import os
import re
import sys

MAX_DIAGS = 500            # hard bound on published diagnostic lines
MAX_OUT_LEN = 200          # per-line output bound
MAX_KNOWN_SOURCES = 5000   # REAL-2 static-roots known-source bound
STATIC_ROOT_MAX = 12       # 6 modules x {main,test} x {scala root} max
# H2 (M8 lane): at most ONE canonical audit root of the EXACT shape
# <repo>/tools/m8/audit/src/main/scala may be added, only for this purpose;
# the total static-root bound therefore rises from 12 to 13. No other root
# shape is permitted and NO new diagnostics fields are ever emitted.
AUDIT_ROOT_MAX = 1
STATIC_ROOT_TOTAL_MAX = STATIC_ROOT_MAX + AUDIT_ROOT_MAX  # 13

SRC_SUFFIX = "browser/src/main/scala/darkforest/browser/"
NAME_RE = re.compile(r"^[A-Za-z0-9_]+\.scala$")
DIR_COMPONENT_RE = re.compile(r"^[A-Za-z0-9_]+$")
STATIC_ROOT_SHAPE_RE = re.compile(
    r"/(server|core|wire|postgres|memory|browser)/src/(main|test)/scala$")
# H2: the ONE additional canonical root shape, exact-match only.
AUDIT_ROOT_SHAPE_RE = re.compile(r"/tools/m8/audit/src/main/scala$")
ANSI_RE = re.compile(r"\x1b\[[0-9;]*[A-Za-z]")

# (a) immediate form: [error] <path>.scala:LINE:COL ...
HDR_IMMEDIATE_RE = re.compile(
    r"^\[(?:ERROR|WARN|error|warning)\]\s+"
    r"(?P<path>\S+\.scala):(?P<line>\d{1,5}):(?P<col>\d{1,5})\b")

# (b/c/d) Scala 3 sbt form: [error] -- [E###] [Category]: <path>.scala:LINE:COL ...
HDR_SCALA3_RE = re.compile(
    r"^\[(?:ERROR|WARN|error|warning)\]\s+--\s+"
    r"(?:\[(?P<code>E\d{3})\]\s*)?"
    r"(?:(?P<cat>[A-Za-z][A-Za-z ]{0,40}?)\s*:\s*)?"
    r"(?P<path>\S+\.scala):(?P<line>\d{1,5}):(?P<col>\d{1,5})\b")

# STRICT FIXED category mapping: E### code -> canonical diagnostic category.
# Codes absent from this map yield a location-only header (never free text).
CATEGORY_MAP = {
    "E006": "Not Found Error",
    "E007": "Type Mismatch Error",
}
# Fixed allowlist of codeless bare category names (form c: "-- Error: ...").
BARE_CATEGORIES = frozenset({"Error"})


def die(msg):
    print("m6-compiler-diagnostics: " + msg, file=sys.stderr)
    sys.exit(2)


def _common_checks(cand, repo_root):
    """Shared fail-closed checks for a normalized candidate path."""
    if not cand.startswith(repo_root + os.sep):
        return None
    if os.path.islink(cand) or not os.path.isfile(cand):
        return None
    if not os.path.realpath(cand).startswith(os.path.realpath(repo_root) + os.sep):
        return None
    return cand


def validate_source_browser(path_token, repo_root, known):
    """Browser mode (M6-ui-*): EXACTLY the previous allowlist behaviour.

    'known' is the set of canonical *.scala BASENAMES directly under the
    browser source dir. Returns the repo-relative path or None.
    """
    if not path_token or "\x00" in path_token:
        return None
    if path_token.startswith("/"):
        cand = os.path.normpath(path_token)
    else:
        cand = os.path.normpath(os.path.join(repo_root, path_token))
    if not cand.startswith(repo_root + os.sep):
        return None
    rel = cand[len(repo_root) + 1:]
    if not rel.startswith(SRC_SUFFIX):
        return None
    name = rel[len(SRC_SUFFIX):]
    if "/" in name or name not in known:
        return None
    checked = _common_checks(cand, repo_root)
    return rel if checked else None


def collect_static_roots(roots):
    """REAL-2 static-roots mode: validate roots, collect known sources.

    Returns (repo_root, known) where 'known' is the set of repo-relative
    POSIX paths of canonical regular nonsymlink *.scala sources under the
    allowed static roots. Fails closed (die) on any shape/containment/size
    violation; absent roots are skipped (they simply allow nothing).
    """
    repo_root = None
    checked = []
    n_module = n_audit = 0
    for r in roots:
        if not r.startswith("/"):
            die("static roots must be absolute paths")
        rn = os.path.normpath(r)
        m = STATIC_ROOT_SHAPE_RE.search(rn)
        if m:
            n_module += 1
        else:
            m = AUDIT_ROOT_SHAPE_RE.search(rn)
            if m:
                n_audit += 1
        if not m:
            die("root %r does not match the allowed static shape "
                "<repo>/{server,core,wire,postgres,memory,browser}/"
                "src/{main,test}/scala (or the single canonical audit shape "
                "<repo>/tools/m8/audit/src/main/scala)" % r)
        if n_module > STATIC_ROOT_MAX:
            die("more than %d module static roots" % STATIC_ROOT_MAX)
        if n_audit > AUDIT_ROOT_MAX:
            die("at most %d canonical audit root is allowed" % AUDIT_ROOT_MAX)
        rr = rn[:m.start()]
        if not rr:
            die("cannot derive a repo root from %r" % r)
        if repo_root is None:
            repo_root = rr
        elif rr != repo_root:
            die("static roots disagree on the repo root")
        checked.append((rn, rn[len(rr) + 1:]))
    if not os.path.isdir(repo_root):
        die("derived repo root %s is not a directory" % repo_root)
    real_repo = os.path.realpath(repo_root)
    known = set()
    for rn, _relroot in checked:
        if not os.path.lexists(rn):
            continue  # absent in this checkout; allows nothing
        if os.path.islink(rn) or not os.path.isdir(rn):
            die("static root %s is a symlink or not a directory" % rn)
        if not os.path.realpath(rn).startswith(real_repo + os.sep):
            die("static root %s escapes the repo root" % rn)
        for dirpath, dirnames, filenames in os.walk(rn):
            # Never descend into symlinked directories (os.walk default does
            # not follow them; prune explicitly for clarity and safety).
            dirnames[:] = [d for d in dirnames
                           if not os.path.islink(os.path.join(dirpath, d))]
            for fn in filenames:
                if not NAME_RE.match(fn):
                    continue
                full = os.path.join(dirpath, fn)
                if os.path.islink(full) or not os.path.isfile(full):
                    continue
                rel = os.path.relpath(full, repo_root).replace(os.sep, "/")
                comps = rel.split("/")
                if any(not DIR_COMPONENT_RE.match(c) for c in comps[:-1]):
                    continue
                known.add(rel)
                if len(known) > MAX_KNOWN_SOURCES:
                    die("known-source bound %d exceeded under static roots"
                        % MAX_KNOWN_SOURCES)
    if not known:
        die("no known canonical .scala sources under the static roots")
    return repo_root, known


def validate_source_static(path_token, repo_root, known):
    """REAL-2 static-roots validation. 'known' is the set of repo-relative
    canonical source paths collected from the allowed static roots.
    Returns the repo-relative path or None."""
    if not path_token or "\x00" in path_token:
        return None
    if path_token.startswith("/"):
        cand = os.path.normpath(path_token)
    else:
        cand = os.path.normpath(os.path.join(repo_root, path_token))
    if not cand.startswith(repo_root + os.sep):
        return None
    rel = cand[len(repo_root) + 1:]
    if rel not in known:
        return None
    checked = _common_checks(cand, repo_root)
    return rel if checked else None


def main():
    if len(sys.argv) < 4:
        die("expected <log-out> <diag-out> then <browser-src-dir> OR "
            "'static-roots' <root>...")
    log_path, diag_path = sys.argv[1], sys.argv[2]

    if sys.argv[3] == "static-roots":
        roots = sys.argv[4:]
        if not roots or len(roots) > STATIC_ROOT_TOTAL_MAX:
            die("static-roots requires between 1 and %d roots"
                % STATIC_ROOT_TOTAL_MAX)
        repo_root, known = collect_static_roots(roots)
        validate = validate_source_static
    else:
        if len(sys.argv) != 4:
            die("browser mode takes exactly 3 arguments "
                "(log-out diag-out src-dir)")
        src_dir = sys.argv[3]
        # repo root is derived from the fixed source-dir suffix; fail closed.
        bare = "/" + SRC_SUFFIX[:-1]
        if not src_dir.endswith(bare):
            die("src-dir must end with %r" % bare)
        repo_root = os.path.normpath(src_dir[: -len(bare)])
        if not os.path.isdir(repo_root):
            die("derived repo root %s is not a directory" % repo_root)
        # Positive allowlist of known browser source names (names only; the
        # tree is listed for BASENAMES only — no source content is read).
        try:
            known = set(n for n in os.listdir(src_dir) if NAME_RE.match(n))
        except OSError as exc:
            die("cannot list source dir %s: %s" % (src_dir, exc))
        if not known:
            die("no known browser sources under %s" % src_dir)
        validate = validate_source_browser

    # New files ONLY in exclusive-create mode: refuse to clobber or append.
    try:
        logf = open(log_path, "xb")
        diagf = open(diag_path, "x", encoding="utf-8")
    except OSError as exc:
        die("cannot create output files exclusively: %s" % exc)

    published = truncated = 0
    try:
        diagf.write(
            "# location-only compiler diagnostic headers (allowlisted; "
            "messages/values/snippets never emitted)\n")
        # Binary line iteration preserves bytes exactly for the verbatim log.
        for raw in sys.stdin.buffer:
            logf.write(raw)  # verbatim pass-through; the log is never read back
            if published >= MAX_DIAGS:
                truncated += 1
                continue
            line = ANSI_RE.sub("", raw.decode("utf-8", "replace")).rstrip("\r\n")
            m = HDR_SCALA3_RE.match(line) or HDR_IMMEDIATE_RE.match(line)
            if not m:
                continue
            rel = validate(m.group("path"), repo_root, known)
            if rel is None:
                continue
            groups = m.groupdict()
            category = None
            code = groups.get("code")
            if code:
                # Strict fixed mapping only; unknown codes -> location only.
                category = CATEGORY_MAP.get(code)
            else:
                bare_cat = (groups.get("cat") or "").strip()
                if bare_cat in BARE_CATEGORIES:
                    category = bare_cat
            out = "%s:%s:%s" % (rel, m.group("line"), m.group("col"))
            if category:
                out += ": " + category
            if len(out) > MAX_OUT_LEN:
                out = out[:MAX_OUT_LEN]
            diagf.write(out + "\n")
            published += 1
        diagf.write("# published=%d truncated_beyond_bound=%d\n" % (
            published, truncated))
    except OSError as exc:
        die("stream write failed: %s" % exc)
    finally:
        logf.close()
        diagf.close()
    sys.exit(0)


if __name__ == "__main__":
    main()
