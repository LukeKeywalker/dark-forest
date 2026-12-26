// BEHAVIORAL tests for the PG lifecycle ownership helpers and cmd_stop, driven
// through a MOCK docker (a bash function that shadows the real command). Pure
// and isolated: temp dirs only, no docker binary, no network, no project state.
//
// These are behavioral pins — NOT string-presence assertions: they execute the
// REAL functions extracted from tools/engine/pg-lifecycle.sh against scripted
// docker states (matching labels, mismatched labels, absent containers, failed
// removal, lingering volumes) and assert exit codes, tracking-file state, and
// the exact calls the lifecycle made (and never made).
import test from "node:test";
import assert from "node:assert/strict";
import { spawnSync } from "node:child_process";
import fs from "node:fs";
import os from "node:os";
import path from "node:path";
import { fileURLToPath } from "node:url";

const REPO = path.resolve(path.dirname(fileURLToPath(import.meta.url)), "../../..");
const LIFECYCLE = path.join(REPO, "tools/engine/pg-lifecycle.sh");
const LIFECYCLE_SRC = fs.readFileSync(LIFECYCLE, "utf8");
// The lifecycle's graceful-stop grace period is a TOP-LEVEL constant; the
// extracted functions reference it, so the harness must define it (set -u).
// Read it from the real script so the mock never drifts from production.
const DF_STOP_GRACE_CONST =
  (LIFECYCLE_SRC.match(/^DF_STOP_GRACE_SECS=[^\n]*$/m) || ["DF_STOP_GRACE_SECS=10"])[0];
// SCALE_PGDATA_MOUNT is a top-level constant verify_scale_mount references; the
// harness must define it (read from the real script so the mock never drifts).
const SCALE_PGDATA_CONST =
  (LIFECYCLE_SRC.match(/^SCALE_PGDATA_MOUNT=[^\n]*$/m) || ["SCALE_PGDATA_MOUNT=/var/lib/postgresql/data"])[0];
// die() is a ONE-LINE function in pg-lifecycle.sh, so extractFunctions (which
// keys on a closing `}` at column 0) cannot pull it out cleanly. Mirror it here
// so extracted functions that call die (e.g. cmd_start) work in the harness.
const DIE_CONST = 'die() { echo "pg-lifecycle: $*" >&2; exit 2; }';
// Top-level constants cmd_start references (the harness must define them under
// set -u). Read from the real script so the tests never drift from production.
function constLine(name) {
  const m = LIFECYCLE_SRC.match(new RegExp(`^${name}=.*$`, "m"));
  assert.ok(m, `constant ${name} not found in pg-lifecycle.sh`);
  return m[0];
}
const CMD_START_CONSTS = [
  constLine("IMAGE"), constLine("MEMORY_LIMIT"), constLine("CPU_LIMIT"),
  constLine("TMPFS_SIZE"), constLine("PGUSER"), constLine("PGPASS"),
  constLine("PGDB"), constLine("PROFILE"),
].join("\n");

// --- extraction: pull real function bodies out of the lifecycle script -------
// Functions close with a `}` at column 0 (the file's style); everything between
// `name() {` and that closing line is the function. SINGLE-LINE functions
// (`name() { ...; }` -- the closing brace is on the SAME line, e.g. clear_run_file,
// host_port, container_exists) are extracted as that single line, so a caller gets
// exactly the named function and not the next function's body.
function extractFunctions(names) {
  const lines = LIFECYCLE_SRC.split("\n");
  const out = [];
  for (const name of names) {
    const start = lines.findIndex((l) => l.startsWith(`${name}() {`));
    assert.notEqual(start, -1, `function ${name}() not found in pg-lifecycle.sh`);
    const line = lines[start];
    if (line.endsWith("}")) { out.push(line); continue; } // single-line function
    let end = start + 1;
    while (end < lines.length && lines[end] !== "}") end++;
    assert.ok(end < lines.length, `function ${name}() has no closing brace`);
    out.push(lines.slice(start, end + 1).join("\n"));
  }
  return out.join("\n\n");
}

// --- the mock docker ---------------------------------------------------------
// A bash function named `docker` shadows the real command (function precedence).
// State lives under $MOCK_DIR: ct/<cid> files hold LABELS:/MOUNTS: lines,
// vol/<name> marker files, behavior markers (fail_stop / stop_lingers / keep_vol /
// fail_rm / rm_lingers / no_autoremove / daemon_inspect_err), and `calls` logs
// every invocation (volume rm is logged FORBIDDEN — it must never happen). The
// `rm` handler MODELS THE VOLUME-LEAK FAILURE MODE (motivated by a synthetic
// run, not a proven production cause): `docker rm -f` removes the container but
// does NOT reclaim its anonymous volume; only the graceful `stop` path lets the
// --rm daemon auto-remove container+volume.
// NOTE for maintainers: this is a JS template literal — bash
// `${...}` expansions are escaped as \${...} and backslash-n as \\n.
const MOCK_DOCKER = `docker() {
  local sub="\${1:-}"; shift || true
  case "$sub" in
    info) return 0 ;;
    image) return 0 ;;  # docker image inspect <IMAGE>: the image is available locally
    inspect)
      local fmt="" cid=""
      while [[ $# -gt 0 ]]; do
        case "$1" in
          -f) fmt="$2"; shift 2 ;;
          *) cid="$1"; shift ;;
        esac
      done
      local f="$MOCK_DIR/ct/$cid"
      # Absent container: a genuine "no such object" UNLESS the scenario forces a
      # daemon-level error (daemon_inspect_err) -- df_target_state must classify
      # that as UNVERIFIABLE, never as disappearance.
      if [[ ! -f "$f" ]]; then
        if [[ -f "$MOCK_DIR/daemon_inspect_err" ]]; then
          echo "Error: error during connect: context deadline exceeded" >&2; return 1
        fi
        # no_such_file / wrong_target simulate NON-not-found failures (a file-level
        # error, or an error about a DIFFERENT resource). df_target_state must NOT
        # read these as absence -- only an exact not-found for THIS kind AND id is.
        if [[ -f "$MOCK_DIR/no_such_file" ]]; then
          echo "Error: No such file or directory" >&2; return 1
        fi
        if [[ -f "$MOCK_DIR/wrong_target" ]]; then
          echo "Error: No such object: some-other-resource-id" >&2; return 1
        fi
        # The real daemon prepends a BLANK LINE to this error; df_target_state's
        # leading * must absorb it (an exact-string match would miss it).
        echo "" >&2; echo "Error: No such object: $cid" >&2; return 1
      fi
      # Plain inspect (no -f): the caller only needs the exit code.
      if [[ -z "$fmt" ]]; then return 0; fi
      if [[ "$fmt" == '{{index .Config.Labels '* ]]; then
        # fmt = {{index .Config.Labels "KEY"}} -> KEY is between the quotes.
        local key
        IFS='"' read -r _pre key _post <<< "$fmt"
        local labels_line; labels_line="$(grep '^LABELS:' "$f" 2>/dev/null || true)"
        local val=""
        for kv in \${labels_line#LABELS: }; do
          if [[ "$kv" == "$key="* ]]; then val="\${kv#*=}"; break; fi
        done
        printf '%s\\n' "$val"; return 0
      fi
      case "$fmt" in
        '{{.HostConfig.AutoRemove}}') if [[ -f "$MOCK_DIR/no_autoremove" ]]; then printf 'false'; else printf 'true'; fi ;;
        '{{.Id}}') printf '%s\\n' "$cid" ;;
        '{{.State.Running}}') printf 'true\\n' ;;
        '{{len .Mounts}}')
          local mline; mline="$(grep '^MOUNTS:' "$f" 2>/dev/null || true)"
          set --
          [[ -n "$mline" ]] && set -- $mline
          printf '%s\\n' "\${2:-0}" ;;
        '{{(index .Mounts 0).Name}}')
          local mline; mline="$(grep '^MOUNTS:' "$f" 2>/dev/null || true)"
          set --
          [[ -n "$mline" ]] && set -- $mline
          printf '%s\\n' "\${3:-}" ;;
        '{{(index .Mounts 0).Type}}')
          if [[ -f "$MOCK_DIR/wrong_type" ]]; then echo "bind"; else echo "volume"; fi ;;
        '{{(index .Mounts 0).Destination}}')
          if [[ -f "$MOCK_DIR/wrong_dest" ]]; then echo "/wrong/dest"; else echo "/var/lib/postgresql/data"; fi ;;
        *) echo "mock-docker: unsupported format: $fmt" >&2; return 3 ;;
      esac ;;
    stop)
      echo "stop $*" >> "$MOCK_DIR/calls"
      local cid=""
      while [[ $# -gt 0 ]]; do cid="$1"; shift; done
      local f="$MOCK_DIR/ct/$cid"
      # fail_stop: the daemon reports a stop failure -> cmd_stop must fail closed
      # (a nonzero stop is NOT proof of disappearance).
      [[ -f "$MOCK_DIR/fail_stop" ]] && return 1
      # stop_lingers: stop REPORTS success but the container SURVIVES -> the
      # bounded disappearance check must catch it (no success, tracking kept).
      [[ -f "$MOCK_DIR/stop_lingers" ]] && return 0
      if [[ -f "$f" ]]; then
        local mline; mline="$(grep '^MOUNTS:' "$f" 2>/dev/null || true)"
        # Graceful exit under --rm: the daemon auto-removes the container AND its
        # anonymous volumes (unless the scenario forces a linger via keep_vol).
        if [[ -n "$mline" && ! -f "$MOCK_DIR/keep_vol" ]]; then
          set -- $mline; shift
          local name
          for name in "$@"; do rm -f "$MOCK_DIR/vol/$name"; done
        fi
        rm -f "$f"
      fi
      return 0 ;;
    rm)
      echo "rm $*" >> "$MOCK_DIR/calls"
      [[ -f "$MOCK_DIR/fail_rm" ]] && return 1
      local cid="\${@: -1}"
      local f="$MOCK_DIR/ct/$cid"
      # rm_lingers: rm REPORTS SUCCESS but the container SURVIVES (a removal
      # that did not take effect): the bounded disappearance check must catch
      # it and cmd_stop must not report success or clear tracking.
      [[ -f "$MOCK_DIR/rm_lingers" ]] && return 0
      # MODELS THE VOLUME-LEAK FAILURE MODE (synthetic-run motivated, not a proven
      # production cause): docker rm -f removes the container but does NOT reclaim
      # its anonymous volume (force-remove bypasses the daemon's --rm volume
      # cleanup). Only a graceful exit reclaims it -- which is exactly why cmd_stop
      # must use bounded docker stop, never rm -f.
      rm -f "$f"
      return 0 ;;
    volume)
      local vsub="\${1:-}"; shift || true
      case "$vsub" in
        inspect)
          echo "volume inspect $*" >> "$MOCK_DIR/calls"
          # Parse -f/--format + the volume name (last non-flag arg) so the
          # format-only probe ({{.Name}}) works; never emit the full document.
          local vfmt="" vname=""
          while [[ $# -gt 0 ]]; do
            case "$1" in
              -f|--format) vfmt="$2"; shift 2 ;;
              *) vname="$1"; shift ;;
            esac
          done
          [[ -n "$vname" ]] || { echo "mock-docker: volume inspect: missing name" >&2; return 9; }
          # Absent volume: a genuine "no such volume" UNLESS a daemon error is
          # forced (daemon_inspect_err) -- never to be read as disappearance.
          # lower_err forces a lower-case variant (the reader is case-insensitive).
          if [[ ! -f "$MOCK_DIR/vol/$vname" ]]; then
            if [[ -f "$MOCK_DIR/daemon_inspect_err" ]]; then
              echo "Error: error during connect: context deadline exceeded" >&2; return 1
            fi
            # no_such_file / wrong_target: NON-not-found failures (file-level error,
            # or an error about a DIFFERENT volume). Must NOT be read as absence.
            if [[ -f "$MOCK_DIR/no_such_file" ]]; then
              echo "Error: No such file or directory" >&2; return 1
            fi
            if [[ -f "$MOCK_DIR/wrong_target" ]]; then
              echo "Error: No such volume: some-other-volume-name" >&2; return 1
            fi
            # volume_get_err: the daemon "get ...: no such volume" not-found variant.
            if [[ -f "$MOCK_DIR/volume_get_err" ]]; then
              echo "" >&2; echo "Error response from daemon: get $vname: no such volume" >&2; return 1
            fi
            echo "" >&2
            if [[ -f "$MOCK_DIR/lower_err" ]]; then
              echo "error: no such volume: $vname" >&2
            else
              echo "Error: No such volume: $vname" >&2
            fi
            return 1
          fi
          if [[ "$vfmt" == "{{.Name}}" ]]; then echo "$vname"; else echo "{}"; fi
          return 0 ;;
        rm)
          echo "FORBIDDEN volume rm $*" >> "$MOCK_DIR/calls"
          return 99 ;;
        *) echo "mock-docker: unexpected volume subcommand: $vsub" >&2; return 9 ;;
      esac ;;
    run)
      echo "run $*" >> "$MOCK_DIR/calls"
      # run_fail: docker run fails (nonzero; NO container id on stdout).
      if [[ -f "$MOCK_DIR/run_fail" ]]; then
        echo "Error: container creation failed" >&2; return 1
      fi
      # Parse the run args into a realistic ct/<cid> fixture.
      local rlabels="" rmnt="" rprofile=""
      while [[ $# -gt 0 ]]; do
        case "$1" in
          --label) rlabels="$rlabels $2"; case "$2" in darkforest.profile=*) rprofile="\${2#darkforest.profile=}";; esac; shift 2 ;;
          --volume) rmnt="$2"; shift 2 ;;
          *) shift ;;
        esac
      done
      # The container id docker run prints to STDOUT (default: a fixed 64-hex).
      # bad_cid prints a non-hex id; fake_cid overrides with a file's content.
      local rcid
      if [[ -f "$MOCK_DIR/bad_cid" ]]; then rcid="not-a-valid-hex-id"
      elif [[ -f "$MOCK_DIR/fake_cid" ]]; then rcid="$(cat "$MOCK_DIR/fake_cid")"
      else rcid="$(printf '%064x' 31337)"
      fi
      # Build the LABELS line. owner_mismatch: the daemon "loses" the run label,
      # so the container is NOT verifiably the new run (ownership must fail).
      local rrun="" kv
      for kv in $rlabels; do case "$kv" in darkforest.run=*) rrun="\${kv#darkforest.run=}";; esac; done
      local lab="darkforest.m1=1 darkforest.lifecycle=pg"
      if [[ -f "$MOCK_DIR/owner_mismatch" ]]; then
        lab="$lab darkforest.run=WRONG-RUN-ID"
      else
        lab="$lab darkforest.run=$rrun"
        if [[ -n "$rprofile" ]]; then lab="$lab darkforest.profile=$rprofile"; fi
      fi
      echo "LABELS: $lab" > "$MOCK_DIR/ct/$rcid"
      # Scale mount (--volume present): a fresh anonymous 64-hex volume at the
      # PGDATA destination. fake_vol overrides the generated name.
      if [[ -n "$rmnt" ]]; then
        local vname
        if [[ -f "$MOCK_DIR/fake_vol" ]]; then vname="$(cat "$MOCK_DIR/fake_vol")"
        else vname="$(printf '%064x' 65535)"
        fi
        echo "MOUNTS: 1 $vname" >> "$MOCK_DIR/ct/$rcid"
        touch "$MOCK_DIR/vol/$vname"
      fi
      echo "$rcid"
      return 0 ;;
    exec)
      echo "exec $*" >> "$MOCK_DIR/calls"
      # not_ready: pg_isready never succeeds (the bounded readiness loop exhausts).
      if [[ -f "$MOCK_DIR/not_ready" ]]; then return 1; fi
      return 0 ;;
    port)
      echo "port $*" >> "$MOCK_DIR/calls"
      # fake_port overrides the mapped port; default: a fixed loopback port.
      if [[ -f "$MOCK_DIR/fake_port" ]]; then cat "$MOCK_DIR/fake_port"
      else echo "127.0.0.1:54320"
      fi
      return 0 ;;
    *) echo "mock-docker: unexpected command: $sub $*" >&2; return 9 ;;
  esac
}`;

function run(tmp, funcs, body) {
  const dir = fs.mkdtempSync(path.join(tmp, "case-"));
  fs.mkdirSync(path.join(dir, "mock", "ct"), { recursive: true });
  fs.mkdirSync(path.join(dir, "mock", "vol"), { recursive: true });
  fs.mkdirSync(path.join(dir, "state"), { recursive: true });
  const script = [
    "#!/usr/bin/env bash",
    "set -u",
    `MOCK_DIR="${dir}/mock"`,
    `STATE_DIR="${dir}/state"`,
    `RUN_FILE="$STATE_DIR/pg.run"`,
    `ENV_FILE="$STATE_DIR/pg.env"`,
    MOCK_DOCKER,
    "sleep() { :; }", // keep the bounded polls instant in tests
    DF_STOP_GRACE_CONST, // top-level constant the extracted functions reference
    SCALE_PGDATA_CONST,  // top-level constant verify_scale_mount references
    DIE_CONST,           // die() mirror (one-line in pg-lifecycle.sh; not extractable)
    CMD_START_CONSTS,    // IMAGE/MEMORY_LIMIT/CPU_LIMIT/TMPFS_SIZE/PG*/PROFILE for cmd_start
    funcs,
    body,
    "",
  ].join("\n");
  const scriptPath = path.join(dir, "harness.sh");
  fs.writeFileSync(scriptPath, script, { mode: 0o755 });
  const res = spawnSync("bash", [scriptPath], { timeout: 30_000, encoding: "utf8" });
  return { ...res, dir };
}

function field(stdout, name) {
  const m = stdout.match(new RegExp(`^${name}=(.*)$`, "m"));
  return m ? m[1] : null;
}

const OWN_FUNCS = extractFunctions([
  "df_target_state", "container_exists", "container_label", "verify_run_ownership",
  "container_gone_bounded", "volume_gone_bounded",
]);
const STOP_FUNCS = extractFunctions([
  "require_docker", "read_run_field", "load_run_record", "clear_run_file", "df_target_state",
  "container_exists", "container_label", "verify_run_ownership",
  "container_gone_bounded", "volume_gone_bounded", "container_auto_remove",
  "verify_scale_mount", "cmd_stop",
]);
// start-path functions: cmd_start + its launch gate + everything the launch and
// failure paths reach (abort_started_run, ownership/ephemeral/mount verification,
// the bounded disappearance probe, tracking write/clear, env + port helpers).
// apply_scale_profile is intentionally NOT included: the startup tests use the
// DEFAULT profile, so the scale-only host-measurement guards are never reached.
const START_FUNCS = extractFunctions([
  "require_docker", "require_no_prior_tracking", "cmd_start", "abort_started_run",
  "verify_run_ownership", "container_exists", "container_label",
  "container_auto_remove", "container_gone_bounded", "df_target_state",
  "verify_scale_mount", "write_run_file", "clear_run_file", "write_env",
  "host_port", "read_run_field",
]);
// Focused function set for DIRECT abort_started_run behavioral tests: the abort
// path + everything it reaches (ownership / ephemeral / mount verification, the
// bounded disappearance probes for BOTH the container AND the volume, tracking
// clear). cmd_start is deliberately excluded -- these tests exercise the abort
// path directly, not through a launch.
const ABORT_FUNCS = extractFunctions([
  "abort_started_run", "verify_run_ownership", "container_exists", "container_label",
  "container_auto_remove", "container_gone_bounded", "volume_gone_bounded",
  "df_target_state", "verify_scale_mount", "clear_run_file",
]);

// Realistic run records. The profile is derived from the run-id prefix (m1-*
// default, m2-scale-* scale); a normal stop requires BOTH pg.run and pg.env to
// be present regular files (start writes both). Stop NEVER reads the env file --
// its contents here are purely synthetic.
const RUN_ID_M1 = "m1-20250102-010101-1001";
const RUN_ID_SCALE = "m2-scale-20250102-010101-1002";
// Container ids recorded in a run file MUST be valid Docker ids (exactly 12 or
// 64 hex chars) -- the load_run_record gate enforces exactly that -- so the
// mock run-file fixtures use realistic 12-hex ids, never arbitrary names.
const CID1 = "a1b2c3d4e5f6";
const CID2 = "b2c3d4e5f6a7";
const RUNFILE_DEFAULT = `printf "NAME=df-m1-pg-${RUN_ID_M1}\\nID=${CID1}\\nRUN=${RUN_ID_M1}\\n" > "$RUN_FILE"; printf "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest\\nDF_PG_USER=darkforest\\n" > "$ENV_FILE"`;
const CT_OK = `printf "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${RUN_ID_M1}\\n" > "$MOCK_DIR/ct/${CID1}"`;

// ---------------------------------------------------------------------------
// Ownership helpers: container_label contract + exact-label verification.
// ---------------------------------------------------------------------------

test("container_label honors the (cid, key) contract: exact values, absent key empty", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-label-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m1-abc-123\\n' > "$MOCK_DIR/ct/c1"
echo "LBL_M1=$(container_label c1 darkforest.m1)"
echo "LBL_LIFE=$(container_label c1 darkforest.lifecycle)"
echo "LBL_RUN=$(container_label c1 darkforest.run)"
echo "LBL_ABSENT=[$(container_label c1 darkforest.nope)]"
echo "LBL_NOCT=[$(container_label ghost darkforest.m1)]"
`;
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  // The behavioral pin for the argument-order defect: real keys must return
  // their values (a swapped-contract implementation returns empty/garbage).
  assert.equal(field(r.stdout, "LBL_M1"), "1");
  assert.equal(field(r.stdout, "LBL_LIFE"), "pg");
  assert.equal(field(r.stdout, "LBL_RUN"), "m1-abc-123");
  assert.equal(field(r.stdout, "LBL_ABSENT"), "[]");
  assert.equal(field(r.stdout, "LBL_NOCT"), "[]");
});

test("verify_run_ownership: exact three-label match verifies; every mismatch rejects", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-own-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=r1\\n' > "$MOCK_DIR/ct/ok"
printf 'LABELS: darkforest.lifecycle=pg darkforest.run=r1\\n' > "$MOCK_DIR/ct/nom1"
printf 'LABELS: darkforest.m1=0 darkforest.lifecycle=pg darkforest.run=r1\\n' > "$MOCK_DIR/ct/m1zero"
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=db darkforest.run=r1\\n' > "$MOCK_DIR/ct/badlife"
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=OTHER\\n' > "$MOCK_DIR/ct/foreign"
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg\\n' > "$MOCK_DIR/ct/norun"
verify_run_ownership ok r1;     echo "V_OK=$?"
verify_run_ownership nom1 r1;   echo "V_NOM1=$?"
verify_run_ownership m1zero r1; echo "V_M1ZERO=$?"
verify_run_ownership badlife r1; echo "V_BADLIFE=$?"
verify_run_ownership foreign r1; echo "V_FOREIGN=$?"
verify_run_ownership norun r1;  echo "V_NORUN=$?"
verify_run_ownership ok r2;     echo "V_WRONGRUN=$?"
verify_run_ownership ghost r1;  echo "V_NOEXIST=$?"
verify_run_ownership ok "";     echo "V_EMPTYRUN=$?"
verify_run_ownership "" r1;     echo "V_EMPTYCID=$?"
`;
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "V_OK"), "0");
  for (const id of ["V_NOM1", "V_M1ZERO", "V_BADLIFE", "V_FOREIGN", "V_NORUN",
                    "V_WRONGRUN", "V_NOEXIST", "V_EMPTYRUN", "V_EMPTYCID"]) {
    assert.equal(field(r.stdout, id), "1", `${id} must reject (1)`);
  }
});

test("bounded disappearance helpers: present->1 gone->0, volumes never deleted", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-gone-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
printf 'LABELS: darkforest.m1=1\\n' > "$MOCK_DIR/ct/c1"
touch "$MOCK_DIR/vol/v1"
container_gone_bounded c1;    echo "CONT_PRESENT=$?"
container_gone_bounded ghost; echo "CONT_ABSENT=$?"
volume_gone_bounded v1;       echo "VOL_PRESENT=$?"
volume_gone_bounded novol;    echo "VOL_ABSENT=$?"
[[ -f "$MOCK_DIR/vol/v1" ]] && echo "VOL_UNTOUCHED=yes" || echo "VOL_UNTOUCHED=no"
grep -q 'FORBIDDEN' "$MOCK_DIR/calls" 2>/dev/null && echo "VOLRM=yes" || echo "VOLRM=no"
`;
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "CONT_PRESENT"), "1"); // exists -> not gone
  assert.equal(field(r.stdout, "CONT_ABSENT"), "0");
  assert.equal(field(r.stdout, "VOL_PRESENT"), "1");
  assert.equal(field(r.stdout, "VOL_ABSENT"), "0");
  assert.equal(field(r.stdout, "VOL_UNTOUCHED"), "yes"); // bounded checks never delete
  assert.equal(field(r.stdout, "VOLRM"), "no");
});

// ---------------------------------------------------------------------------
// cmd_stop behavior: success only on verified removal; tracking kept on failure.
// ---------------------------------------------------------------------------

test("cmd_stop happy path (default profile): bounded graceful stop (never rm -f), clears tracking", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop1-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
${CT_OK}
${RUNFILE_DEFAULT}
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"
grep -qx 'rm -f ${CID1}' "$MOCK_DIR/calls" 2>/dev/null && echo "RM_CALLED=yes" || echo "RM_CALLED=no"
grep -q 'FORBIDDEN' "$MOCK_DIR/calls" 2>/dev/null && echo "VOLRM=yes" || echo "VOLRM=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "0");
  assert.equal(field(r.stdout, "RUNFILE"), "absent"); // tracking cleared ONLY on success
  assert.equal(field(r.stdout, "STOP_CALLED"), "yes"); // bounded graceful stop is the removal path
  assert.equal(field(r.stdout, "RM_CALLED"), "no");   // force-remove NEVER used (it leaks the volume)
  assert.equal(field(r.stdout, "VOLRM"), "no");
  assert.match(r.stdout, /stopped run-owned container/);
});

test("cmd_stop NEGATIVE: failed bounded stop is never success and never clears tracking", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop2-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
${CT_OK}
${RUNFILE_DEFAULT}
touch "$MOCK_DIR/fail_stop"
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // tracking KEPT on failure
  assert.match(r.stderr, /bounded docker stop.*failed/);
  assert.doesNotMatch(r.stdout, /stopped run-owned/, "no success report on failed stop");
});

test("cmd_stop NEGATIVE: a stop that leaves the container present keeps tracking", (t) => {
  // stop REPORTS success but the container survives: the bounded disappearance
  // check must catch it — success/tracking-clearing require exact disappearance.
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop2b-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
${CT_OK}
${RUNFILE_DEFAULT}
touch "$MOCK_DIR/stop_lingers"
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "STOP_CALLED"), "yes"); // graceful stop was attempted
  assert.equal(field(r.stdout, "RC"), "2");             // but success is NOT reported
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // tracking KEPT
  assert.doesNotMatch(r.stdout, /stopped run-owned/, "no success report when container lingers");
  assert.match(r.stderr, /not verifiably gone after bounded stop/);
});

test("cmd_stop NEGATIVE: foreign/mismatched labels -> refuse, never remove, keep tracking", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop3-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=OTHER-RUN\\n' > "$MOCK_DIR/ct/${CID1}"
${RUNFILE_DEFAULT}
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
grep -qx 'rm -f ${CID1}' "$MOCK_DIR/calls" 2>/dev/null && echo "RM_CALLED=yes" || echo "RM_CALLED=no"
[[ -f "$MOCK_DIR/ct/${CID1}" ]] && echo "CT_KEPT=yes" || echo "CT_KEPT=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "RM_CALLED"), "no"); // unknown/mismatched resource untouched
  assert.equal(field(r.stdout, "CT_KEPT"), "yes");
  assert.match(r.stderr, /refusing to touch it/);
});

test("cmd_stop: tracked container already gone -> clears tracking, no removal attempted", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop4-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = `
${RUNFILE_DEFAULT}
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
grep -qx 'rm -f ${CID1}' "$MOCK_DIR/calls" 2>/dev/null && echo "RM_CALLED=yes" || echo "RM_CALLED=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "0");
  assert.equal(field(r.stdout, "RUNFILE"), "absent");
  assert.equal(field(r.stdout, "RM_CALLED"), "no");
  assert.match(r.stdout, /already gone/);
});

test("cmd_stop scale happy: --rm auto-removal confirmed, bounded checks pass", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop5-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "a".repeat(64); // valid 64-hex anonymous volume name
  const body = `
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale\\nMOUNTS: 1 ${vol}\\n' > "$MOCK_DIR/ct/${CID1}"
touch "$MOCK_DIR/vol/${vol}"
printf 'NAME=df-x\\nID=${CID1}\\nRUN=m2-scale-r1\\nVOLUME=${vol}\\nBACKING=/var/lib/docker\\n' > "$RUN_FILE"
printf 'DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest\\n' > "$ENV_FILE"
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_LEFT=yes" || echo "VOL_LEFT=no"
grep -q 'FORBIDDEN' "$MOCK_DIR/calls" 2>/dev/null && echo "VOLRM=yes" || echo "VOLRM=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "0", r.stderr);
  assert.equal(field(r.stdout, "RUNFILE"), "absent");
  assert.equal(field(r.stdout, "VOL_LEFT"), "no"); // auto-removed with the container
  assert.equal(field(r.stdout, "VOLRM"), "no");    // standalone volume rm NEVER used
  assert.match(r.stdout, /auto-removed with container/);
});

test("cmd_stop scale NEGATIVE: lingering volume fails loudly, keeps tracking, never deletes", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop6-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "b".repeat(64);
  const body = `
printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale\\nMOUNTS: 1 ${vol}\\n' > "$MOCK_DIR/ct/${CID1}"
touch "$MOCK_DIR/vol/${vol}"
touch "$MOCK_DIR/keep_vol"
printf 'NAME=df-x\\nID=${CID1}\\nRUN=m2-scale-r1\\nVOLUME=${vol}\\nBACKING=/var/lib/docker\\n' > "$RUN_FILE"
printf 'DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest\\n' > "$ENV_FILE"
cmd_stop; echo "RC=$?"
[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"
[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_KEPT=yes" || echo "VOL_KEPT=no"
grep -q 'FORBIDDEN' "$MOCK_DIR/calls" 2>/dev/null && echo "VOLRM=yes" || echo "VOLRM=no"
`;
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // tracking kept for recovery
  assert.equal(field(r.stdout, "VOL_KEPT"), "yes");    // never force-deleted
  assert.equal(field(r.stdout, "VOLRM"), "no");
  assert.match(r.stderr, /still present after --rm container removal/);
});

test("cmd_stop scale NEGATIVE: malformed VOLUME (non-hex) and mount-mismatch ownership both refuse, keep tracking", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stop7-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const volHex = "c".repeat(64);
  const volLive = "d".repeat(64);
  const body = [
    "# non-64-hex recorded VOLUME on an m2-scale run -> rejected at validation",
    "printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale\\nMOUNTS: 1 myvol\\n' > \"$MOCK_DIR/ct/a1b2c3d4e5f6\"",
    "printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m2-scale-r1\\nVOLUME=myvol\\nBACKING=/var/lib/docker\\n' > \"$RUN_FILE\"; printf 'DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest\\n' > \"$ENV_FILE\"",
    "cmd_stop; echo \"RC1=$?\"",
    "[[ -f \"$RUN_FILE\" ]] && echo \"RF1=present\" || echo \"RF1=absent\"",
    "# 64-hex recorded but the LIVE mount is a DIFFERENT volume -> refuses",
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale\\nMOUNTS: 1 ${volLive}\\n' > "$MOCK_DIR/ct/b2c3d4e5f6a7"`,
    `printf 'NAME=df-x\\nID=b2c3d4e5f6a7\\nRUN=m2-scale-r1\\nVOLUME=${volHex}\\nBACKING=/var/lib/docker\\n' > "$RUN_FILE"`,
    "cmd_stop; echo \"RC2=$?\"",
    "[[ -f \"$RUN_FILE\" ]] && echo \"RF2=present\" || echo \"RF2=absent\"",
    "grep -qx 'rm -f a1b2c3d4e5f6' \"$MOCK_DIR/calls\" 2>/dev/null && echo \"RM1=yes\" || echo \"RM1=no\"",
    "grep -qx 'rm -f b2c3d4e5f6a7' \"$MOCK_DIR/calls\" 2>/dev/null && echo \"RM2=yes\" || echo \"RM2=no\"",
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "RC1"), "2"); // non-hex VOLUME: rejected at validation
  assert.equal(field(r.stdout, "RF1"), "present");
  assert.equal(field(r.stdout, "RC2"), "2"); // live mount != recorded volume
  assert.equal(field(r.stdout, "RF2"), "present");
  assert.equal(field(r.stdout, "RM1"), "no"); // no removal attempted in either case
  assert.equal(field(r.stdout, "RM2"), "no");
  assert.match(r.stderr, /VOLUME is malformed/);     // subcase 1: validation refusal
  assert.match(r.stderr, /ownership unconfirmable/); // subcase 2: mount mismatch
});

// ---------------------------------------------------------------------------
// Round-8 lifecycle-safety regressions (SCALE volume leak + fail-closed gates).
// All mocked; NO real docker/PG/state is ever touched (private tmp root only).
// ---------------------------------------------------------------------------

test("regression (SCALE volume leak): force rm -f leaves the anon volume behind, but the lifecycle's bounded stop honors --rm and reclaims it", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-rmbug-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "e".repeat(64); // valid 64-hex anonymous volume name
  const body = [
    `# (1) the WRONG path (volume-leak failure mode): force-removing a run-owned`,
    `# --rm container removes it but LEAVES its anonymous PGDATA volume behind.`,
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=r1" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "MOUNTS: 1 ${vol}" >> "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `docker rm -f a1b2c3d4e5f6`,
    `[[ -f "$MOCK_DIR/ct/a1b2c3d4e5f6" ]] && echo "CT1_LEFT=yes" || echo "CT1_LEFT=no"`,
    `[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_LINGERED=yes" || echo "VOL_LINGERED=no"`,
    `# (2) the FIXED path: a fresh scale container stopped via cmd_stop -- the bounded`,
    `# graceful stop lets --rm reclaim the container AND the volume; rm -f is never used.`,
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale" > "$MOCK_DIR/ct/b2c3d4e5f6a7"`,
    `echo "MOUNTS: 1 ${vol}" >> "$MOCK_DIR/ct/b2c3d4e5f6a7"`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=b2c3d4e5f6a7" >> "$RUN_FILE"`,
    `echo "RUN=m2-scale-r1" >> "$RUN_FILE"`,
    `echo "VOLUME=${vol}" >> "$RUN_FILE"`,
    `echo "BACKING=/var/lib/docker" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_AFTER_STOP=yes" || echo "VOL_AFTER_STOP=no"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  // (1) the bug: rm -f removed the container but the anonymous volume lingered
  assert.equal(field(r.stdout, "CT1_LEFT"), "no");
  assert.equal(field(r.stdout, "VOL_LINGERED"), "yes");
  // (2) the fix: bounded graceful stop reclaimed container + volume, cleared tracking
  assert.equal(field(r.stdout, "RC"), "0");
  assert.equal(field(r.stdout, "VOL_AFTER_STOP"), "no");
  assert.equal(field(r.stdout, "RUNFILE"), "absent");
  assert.equal(field(r.stdout, "STOP_CALLED"), "yes");
  assert.doesNotMatch(r.stderr, /FORBIDDEN/, "no standalone volume removal");
});

test("regression (fail-closed): a daemon inspect error is never read as disappearance - pointer kept", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-daemonerr-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# container present; the bounded VERIFICATION of absence hits a daemon error.`,
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m1-r1" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m1-r1" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `# the stop succeeds (container removed) but absence cannot be verified ->`,
    `# a daemon error must NOT be mistaken for disappearance; tracking is KEPT.`,
    `touch "$MOCK_DIR/daemon_inspect_err"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // pointer KEPT (not cleared on a false negative)
  assert.match(r.stderr, /not verifiably gone after bounded stop/);
});

test("regression (fail-closed): a tracked container that is not --rm (AutoRemove) is refused - pointer kept, no stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-autorm-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m1-r1" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m1-r1" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `# AutoRemove=false: the container is not ephemeral -> refuse, never stop it.`,
    `touch "$MOCK_DIR/no_autoremove"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
    `[[ -f "$MOCK_DIR/ct/a1b2c3d4e5f6" ]] && echo "CT_KEPT=yes" || echo "CT_KEPT=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // pointer KEPT
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");  // refused BEFORE any stop
  assert.equal(field(r.stdout, "CT_KEPT"), "yes");     // container untouched
  assert.match(r.stderr, /not --rm/);
});

test("regression (fail-closed): a default-run container carrying the scale profile label is refused - pointer kept", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-profile-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# default run (no VOLUME recorded) but the live container carries profile=scale`,
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m1-r1 darkforest.profile=scale" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m1-r1" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // pointer KEPT
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");  // refused BEFORE any stop
  assert.match(r.stderr, /carries the scale profile label/);
});

// ---------------------------------------------------------------------------
// Round-9 lifecycle-safety regressions (start refusal, stale partial pointer,
// scale fail-closed gates, set -e-safe + case-insensitive target probing).
// All mocked; NO real docker/PG/state is ever touched (private tmp root only).
// ---------------------------------------------------------------------------

test("regression (start refusal): pre-existing tracking with a missing container but a lingering volume blocks launch, keeps the pointer, and never stops or runs", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-startrefuse-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "f".repeat(64);
  const body = [
    `# recovery state: pg.run records a scale VOLUME, the container is GONE, and`,
    `# the anonymous volume still LINGERS. Launch must refuse (fail closed), keep`,
    `# the pointer, and NOT tear down (stop) or launch (run) anything.`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=r1" >> "$RUN_FILE"`,
    `echo "VOLUME=${vol}" >> "$RUN_FILE"`,
    `# no ct/a1b2c3d4e5f6 file -> the container is absent; the volume lingers:`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `# cmd_start dies (exit 2); run it in a subshell so the harness can assert.`,
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);             // harness completes; refusal captured via RC
  assert.equal(field(r.stdout, "RC"), "2");         // cmd_start failed closed (exit 2)
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // pointer KEPT (recovery state preserved)
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");  // no implicit teardown
  assert.doesNotMatch(r.stderr, /unexpected command/, "no docker run (or other subcommand) attempted");
  assert.match(r.stderr, /refusing to start over pre-existing run tracking/);
});

test("regression (cmd_stop stale partial): a tracking file with no container id fails closed and NEVER clears the partial pointer", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-stalepartial-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# malformed/partial run file: NAME + RUN + a VOLUME recovery record, but NO`,
    `# container id. cmd_stop must refuse to clear it and keep the pointer.`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "RUN=m1-r1" >> "$RUN_FILE"`,
    `echo "VOLUME=somevolume" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");            // fail closed
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // partial pointer KEPT
  assert.equal(field(r.stdout, "STOP_CALLED"), "no"); // no stop attempted
  assert.match(r.stderr, /refusing to clear a partial pointer/);
});

test("regression (scale fail-closed): a mount at the wrong PGDATA destination refuses - pointer kept, no stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-wrongdest-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "9".repeat(64);
  const body = [
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "MOUNTS: 1 ${vol}" >> "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `touch "$MOCK_DIR/wrong_dest"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m2-scale-r1" >> "$RUN_FILE"`,
    `echo "VOLUME=${vol}" >> "$RUN_FILE"`,
    `echo "BACKING=/var/lib/docker" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /failed scale-mount verification|destination mismatch/);
});

test("regression (scale fail-closed): a non-volume (bind) PGDATA mount refuses - pointer kept, no stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-wrongtype-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "9".repeat(64);
  const body = [
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1 darkforest.profile=scale" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "MOUNTS: 1 ${vol}" >> "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `touch "$MOCK_DIR/wrong_type"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m2-scale-r1" >> "$RUN_FILE"`,
    `echo "VOLUME=${vol}" >> "$RUN_FILE"`,
    `echo "BACKING=/var/lib/docker" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /failed scale-mount verification|not a Docker volume/);
});

test("regression (scale fail-closed): a VOLUME run whose container lacks the live profile=scale label refuses - pointer kept, no stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-wrongprofile-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol = "9".repeat(64);
  const body = [
    `# VOLUME recorded (scale run) but the live container has NO profile=scale label`,
    `echo "LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=m2-scale-r1" > "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "MOUNTS: 1 ${vol}" >> "$MOCK_DIR/ct/a1b2c3d4e5f6"`,
    `echo "NAME=df-x" > "$RUN_FILE"`,
    `echo "ID=a1b2c3d4e5f6" >> "$RUN_FILE"`,
    `echo "RUN=m2-scale-r1" >> "$RUN_FILE"`,
    `echo "VOLUME=${vol}" >> "$RUN_FILE"`,
    `echo "BACKING=/var/lib/docker" >> "$RUN_FILE"`,
    `echo "DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest" > "$ENV_FILE"`,
    `cmd_stop; echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /lacks the live darkforest.profile=scale label/);
});

test("regression: df_target_state is set -e safe and matches 'no such' case-insensitively", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-sete-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `set -e`,
    `echo "LABELS: darkforest.m1=1" > "$MOCK_DIR/ct/c1"`,
    `echo "CT_PRESENT=$(df_target_state container c1)"`,
    `echo "CT_ABSENT=$(df_target_state container ghost)"`,
    `# LOWER-CASE 'no such volume' must still classify as verified absent (1).`,
    `touch "$MOCK_DIR/lower_err"`,
    `echo "VOL_LOWER_ABSENT=$(df_target_state volume novol)"`,
    `echo "SURVIVED_SET_E=yes"`,
  ].join("\n");
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(r.status, 0, r.stderr);
  assert.equal(field(r.stdout, "CT_PRESENT"), "0");
  assert.equal(field(r.stdout, "CT_ABSENT"), "1");
  assert.equal(field(r.stdout, "VOL_LOWER_ABSENT"), "1");
  assert.equal(field(r.stdout, "SURVIVED_SET_E"), "yes");
});

// --- round 9 hazard regressions (all offline; fake docker stub only) ---------
// Hazard 1: df_target_state must classify ONLY an exact daemon not-found for the
// REQUESTED kind AND id as verified absence; every other error fails closed.
// Hazard 2: cmd_stop must validate the run record (symlink / incomplete pair /
// malformed / duplicate / partial-scale / profile-mismatch) BEFORE any probe or
// action, never follow a symlink, never read the env file, and treat a clean
// confirmed-absent record as the only gracefully-clearable case.
// Hazard 3: cmd_start must capture the real container id from stdout, write
// recovery tracking as early as safe, and on any failure use ONE verified stop
// (abort_started_run) -- never a second reclaim, never a wide inventory, never
// ignoring a failed stop. On ambiguity it RETAINS recovery state + fails loudly.

test("regression (target probing): df_target_state treats ONLY exact kind+id not-found as verified absence; file-level and wrong-target errors fail closed", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-probe-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# Container: exact 'No such object: <id>' -> verified absent (1).`,
    `echo "CT_NOTFOUND=$(df_target_state container ghost)"`,
    `# Container: present -> 0.`,
    `echo "LABELS: darkforest.m1=1" > "$MOCK_DIR/ct/here"`,
    `echo "CT_PRESENT=$(df_target_state container here)"`,
    `# Container: file-level error -> UNVERIFIABLE (2), NOT absence.`,
    `touch "$MOCK_DIR/no_such_file"`,
    `echo "CT_NOFILE=$(df_target_state container ghost)"`,
    `# Container: wrong-target (error about a DIFFERENT resource) -> UNVERIFIABLE (2).`,
    `rm -f "$MOCK_DIR/no_such_file"; touch "$MOCK_DIR/wrong_target"`,
    `echo "CT_WRONGTARGET=$(df_target_state container ghost)"`,
    `rm -f "$MOCK_DIR/wrong_target"`,
    `# Volume: exact 'No such volume: <name>' -> verified absent (1).`,
    `echo "VOL_NOTFOUND=$(df_target_state volume novol)"`,
    `# Volume: 'get <name>: no such volume' variant -> verified absent (1).`,
    `touch "$MOCK_DIR/volume_get_err"`,
    `echo "VOL_GETVAR=$(df_target_state volume novol)"`,
    `# Volume: file-level error -> UNVERIFIABLE (2).`,
    `rm -f "$MOCK_DIR/volume_get_err"; touch "$MOCK_DIR/no_such_file"`,
    `echo "VOL_NOFILE=$(df_target_state volume novol)"`,
    `# Volume: wrong-target -> UNVERIFIABLE (2).`,
    `rm -f "$MOCK_DIR/no_such_file"; touch "$MOCK_DIR/wrong_target"`,
    `echo "VOL_WRONGTARGET=$(df_target_state volume novol)"`,
    `rm -f "$MOCK_DIR/wrong_target"`,
  ].join("\n");
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(field(r.stdout, "CT_NOTFOUND"), "1");
  assert.equal(field(r.stdout, "CT_PRESENT"), "0");
  assert.equal(field(r.stdout, "CT_NOFILE"), "2");
  assert.equal(field(r.stdout, "CT_WRONGTARGET"), "2");
  assert.equal(field(r.stdout, "VOL_NOTFOUND"), "1");
  assert.equal(field(r.stdout, "VOL_GETVAR"), "1");
  assert.equal(field(r.stdout, "VOL_NOFILE"), "2");
  assert.equal(field(r.stdout, "VOL_WRONGTARGET"), "2");
});

test("regression (target probing): a LONGER id that merely starts with the queried id is not mis-read as its absence (no trailing wildcard)", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-longerid-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# The daemon reports a not-found for a DIFFERENT, LONGER resource id.`,
    `touch "$MOCK_DIR/wrong_target"`,
    `# Querying a strict PREFIX of that reported id must NOT count as absence.`,
    `echo "CT_PREFIX=$(df_target_state container some)"`,
    `echo "CT_EXACT=$(df_target_state container some-other-resource-id)"`,
    `echo "VOL_PREFIX=$(df_target_state volume some-other)"`,
    `echo "VOL_EXACT=$(df_target_state volume some-other-volume-name)"`,
    `rm -f "$MOCK_DIR/wrong_target"`,
  ].join("\n");
  const r = run(tmp, OWN_FUNCS, body);
  assert.equal(field(r.stdout, "CT_PREFIX"), "2");  // "some" prefixes the reported id -> NOT absence
  assert.equal(field(r.stdout, "CT_EXACT"), "1");   // exact reported id -> verified absence
  assert.equal(field(r.stdout, "VOL_PREFIX"), "2"); // "some-other" prefixes -> NOT absence
  assert.equal(field(r.stdout, "VOL_EXACT"), "1");  // exact -> verified absence
});

test("regression (run-record validation): a symlinked pg.run is refused before any probe -- never followed, pointer and target kept, nothing stopped", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-symlink-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m1-r1\\n' > "$STATE_DIR/real.run"`,
    `ln -s "$STATE_DIR/real.run" "$RUN_FILE"`,
    `printf 'DF_PG_URL=jdbc:postgresql://127.0.0.1:5432/darkforest\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "SYM_RC=$?"`,
    `[[ -L "$RUN_FILE" ]] && echo "SYM_STILL_LINK=yes" || echo "SYM_STILL_LINK=no"`,
    `[[ -f "$STATE_DIR/real.run" ]] && echo "TARGET_KEPT=yes" || echo "TARGET_KEPT=no"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "SYM_STOP=yes" || echo "SYM_STOP=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "SYM_RC"), "2");
  assert.equal(field(r.stdout, "SYM_STILL_LINK"), "yes");
  assert.equal(field(r.stdout, "TARGET_KEPT"), "yes");
  assert.equal(field(r.stdout, "SYM_STOP"), "no");
  assert.match(r.stderr, /symlink/);
});

test("regression (run-record validation): duplicate, missing-RUN, unknown-prefix, and profile-mismatched records are all rejected before any probe; pointer kept, nothing stopped", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-malformed-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# (1) duplicate ID field -> rejected at validation`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nID=b2c3d4e5f6a7\\nRUN=m1-r1\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "DUP_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "DUP_PTR=present" || echo "DUP_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `# (2) missing RUN -> a partial pointer, refused and kept`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "NORUN_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "NORUN_PTR=present" || echo "NORUN_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `# (3) unrecognized RUN prefix -> refused`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=weird-id\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "PREFIX_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "PREFIX_PTR=present" || echo "PREFIX_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `# (4) default (m1) run carrying scale VOLUME -> profile/field mismatch`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m1-r1\\nVOLUME=abc\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "MISMATCH_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "MISMATCH_PTR=present" || echo "MISMATCH_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "ANY_STOP=yes" || echo "ANY_STOP=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "DUP_RC"), "2");
  assert.equal(field(r.stdout, "DUP_PTR"), "present");
  assert.equal(field(r.stdout, "NORUN_RC"), "2");
  assert.equal(field(r.stdout, "NORUN_PTR"), "present");
  assert.equal(field(r.stdout, "PREFIX_RC"), "2");
  assert.equal(field(r.stdout, "PREFIX_PTR"), "present");
  assert.equal(field(r.stdout, "MISMATCH_RC"), "2");
  assert.equal(field(r.stdout, "MISMATCH_PTR"), "present");
  assert.equal(field(r.stdout, "ANY_STOP"), "no");
  assert.match(r.stderr, /duplicate 'ID' field/);
  assert.match(r.stderr, /missing RUN/);
  assert.match(r.stderr, /unrecognized profile prefix/);
  assert.match(r.stderr, /carries scale data/);
});

test("regression (run-record validation): an m2-scale record missing VOLUME or BACKING is partial scale data -- rejected, kept, nothing stopped", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-scalepartial-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const vol64 = "a".repeat(64);
  const body = [
    `# (1) m2-scale run with NO VOLUME -> partial scale data, rejected`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m2-scale-r1\\nBACKING=/var/lib/docker\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "NOVOL_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "NOVOL_PTR=present" || echo "NOVOL_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `# (2) m2-scale run with VOLUME but NO BACKING -> partial scale data, rejected`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m2-scale-r1\\nVOLUME=${vol64}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `cmd_stop; echo "NOBACK_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "NOBACK_PTR=present" || echo "NOBACK_PTR=absent"`,
    `rm -f "$RUN_FILE" "$ENV_FILE"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "ANY_STOP=yes" || echo "ANY_STOP=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "NOVOL_RC"), "2");
  assert.equal(field(r.stdout, "NOVOL_PTR"), "present");
  assert.equal(field(r.stdout, "NOBACK_RC"), "2");
  assert.equal(field(r.stdout, "NOBACK_PTR"), "present");
  assert.equal(field(r.stdout, "ANY_STOP"), "no");
  assert.match(r.stderr, /missing VOLUME/);
  assert.match(r.stderr, /missing BACKING/);
});

test("regression (run-record validation): a normal stop with pg.run present but pg.env MISSING is ambiguous -- refused, pointer kept, env file never read", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-noenv-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `# pg.run present, pg.env ABSENT -> incomplete pair, ambiguous; refuse.`,
    `printf 'NAME=df-x\\nID=a1b2c3d4e5f6\\nRUN=m1-r1\\n' > "$RUN_FILE"`,
    `# NOTE: no pg.env is created on purpose.`,
    `cmd_stop; echo "NOENV_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "NOENV_PTR=present" || echo "NOENV_PTR=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "NOENV_STOP=yes" || echo "NOENV_STOP=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "NOENV_RC"), "2");
  assert.equal(field(r.stdout, "NOENV_PTR"), "present");
  assert.equal(field(r.stdout, "NOENV_STOP"), "no");
  assert.match(r.stderr, /incomplete run tracking/);
});

test("regression (run-record validation): nothing tracked at all is a clean no-op -- rc 0, nothing stopped, nothing created", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-nothing-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `cmd_stop; echo "EMPTY_RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "EMPTY_PTR=present" || echo "EMPTY_PTR=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "EMPTY_STOP=yes" || echo "EMPTY_STOP=no"`,
  ].join("\n");
  const r = run(tmp, STOP_FUNCS, body);
  assert.equal(field(r.stdout, "EMPTY_RC"), "0");
  assert.equal(field(r.stdout, "EMPTY_PTR"), "absent");
  assert.equal(field(r.stdout, "EMPTY_STOP"), "no");
});

test("regression (startup): a failed docker run is a loud failure -- no tracking written, no container, and NO stop is attempted", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-runfail-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `touch "$MOCK_DIR/run_fail"`,
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `[[ -f "$ENV_FILE" ]] && echo "ENVFILE=present" || echo "ENVFILE=absent"`,
    `grep -q '^run ' "$MOCK_DIR/calls" 2>/dev/null && echo "RUN_CALLED=yes" || echo "RUN_CALLED=no"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "absent");
  assert.equal(field(r.stdout, "ENVFILE"), "absent");
  assert.equal(field(r.stdout, "RUN_CALLED"), "yes");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /docker run failed/);
});

test("regression (startup): a non-hex container id on docker run stdout is rejected -- no tracking written, no stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-badcid-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `touch "$MOCK_DIR/bad_cid"`,
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "absent");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /not a valid container id/);
});

test("regression (startup): an owner-mismatched new container RETAINS recovery tracking and is never stopped (ambiguity fails loud)", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-ownermis-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `touch "$MOCK_DIR/owner_mismatch"`,
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // early tracking RETAINED
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");  // never touch an unverified container
  assert.match(r.stderr, /retaining recovery state/);
});

test("regression (startup): a readiness failure reclaims via ONE verified stop -- exactly one stop call, tracking cleared, loud failure", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-notready-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `touch "$MOCK_DIR/not_ready"`,
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `STOP_N=$(grep -c '^stop ' "$MOCK_DIR/calls" 2>/dev/null || true)`,
    `echo "STOP_N=$STOP_N"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "absent"); // verifiably reclaimed -> tracking dropped
  assert.equal(field(r.stdout, "STOP_N"), "1");        // SINGLE stop; no repeated reclaim
  assert.match(r.stderr, /did not become ready/);
});

test("regression (startup happy): a clean default start writes recovery tracking, reaches readiness, maps a port, writes the env file, and never stops", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-starthappy-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const body = [
    `(cmd_start); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `[[ -f "$ENV_FILE" ]] && echo "ENVFILE=present" || echo "ENVFILE=absent"`,
    `grep -q '^run ' "$MOCK_DIR/calls" 2>/dev/null && echo "RUN_CALLED=yes" || echo "RUN_CALLED=no"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, START_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "0");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "ENVFILE"), "present");
  assert.equal(field(r.stdout, "RUN_CALLED"), "yes");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stdout, /started df-m1-pg-/);
  assert.match(r.stdout, /127\.0\.0\.1:54320/);
});

// ---------------------------------------------------------------------------
// Round-9 FINAL safety: DIRECT abort_started_run behavior. The startup failure
// path must verify scale ownership (live profile label + live mount == recorded
// 64-hex volume) BEFORE the single stop, and must verify the VOLUME disappeared
// (not just the container) before clearing recovery tracking.
// ---------------------------------------------------------------------------

test("abort_started_run (scale POSITIVE): verifies profile label + live mount == recorded 64-hex volume, reclaims container AND volume via the single stop, then clears tracking", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-abortok-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const cid = CID1;
  const runId = "m2-scale-r1";
  const vol = "a".repeat(64);
  const body = [
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${runId} darkforest.profile=scale\\nMOUNTS: 1 ${vol}\\n' > "$MOCK_DIR/ct/${cid}"`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `printf 'NAME=x\\nID=${cid}\\nRUN=${runId}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `(abort_started_run "${cid}" "${runId}" "${vol}"); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `[[ -f "$ENV_FILE" ]] && echo "ENVFILE=present" || echo "ENVFILE=absent"`,
    `[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_LEFT=yes" || echo "VOL_LEFT=no"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
    `grep -q '^rm ' "$MOCK_DIR/calls" 2>/dev/null && echo "RM_CALLED=yes" || echo "RM_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, ABORT_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "0");
  assert.equal(field(r.stdout, "RUNFILE"), "absent"); // tracking cleared ONLY on full reclaim
  assert.equal(field(r.stdout, "ENVFILE"), "absent");
  assert.equal(field(r.stdout, "VOL_LEFT"), "no");    // volume reclaimed with the container
  assert.equal(field(r.stdout, "STOP_CALLED"), "yes");
  assert.equal(field(r.stdout, "RM_CALLED"), "no");   // never a force-remove / deletion
});

test("abort_started_run (scale NEGATIVE): a volume that lingers after the stop KEEPS recovery tracking and fails loud (never force-deleted)", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-abortlinger-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const cid = CID1;
  const runId = "m2-scale-r1";
  const vol = "b".repeat(64);
  const body = [
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${runId} darkforest.profile=scale\\nMOUNTS: 1 ${vol}\\n' > "$MOCK_DIR/ct/${cid}"`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `touch "$MOCK_DIR/keep_vol"`,
    `printf 'NAME=x\\nID=${cid}\\nRUN=${runId}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `(abort_started_run "${cid}" "${runId}" "${vol}"); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `[[ -f "$MOCK_DIR/vol/${vol}" ]] && echo "VOL_KEPT=yes" || echo "VOL_KEPT=no"`,
    `grep -q '^rm ' "$MOCK_DIR/calls" 2>/dev/null && echo "RM_CALLED=yes" || echo "RM_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, ABORT_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // recovery tracking RETAINED
  assert.equal(field(r.stdout, "VOL_KEPT"), "yes");    // lingering volume never force-deleted
  assert.equal(field(r.stdout, "RM_CALLED"), "no");
  assert.match(r.stderr, /not verifiably gone after the bounded stop/);
});

test("abort_started_run (scale NEGATIVE): live mount != recorded volume is ownership ambiguity -- retains tracking, fails loud, NO stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-abortwrongvol-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const cid = CID1;
  const runId = "m2-scale-r1";
  const liveVol = "d".repeat(64);
  const recVol = "c".repeat(64);
  const body = [
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${runId} darkforest.profile=scale\\nMOUNTS: 1 ${liveVol}\\n' > "$MOCK_DIR/ct/${cid}"`,
    `touch "$MOCK_DIR/vol/${liveVol}"`,
    `printf 'NAME=x\\nID=${cid}\\nRUN=${runId}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `(abort_started_run "${cid}" "${runId}" "${recVol}"); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, ABORT_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no"); // ambiguity -> never stop
  assert.match(r.stderr, /ownership unconfirmable/);
});

test("abort_started_run (scale NEGATIVE): a recorded scale volume whose container lacks the live profile=scale label retains tracking, fails loud, NO stop", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-abortwrongprof-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const cid = CID1;
  const runId = "m2-scale-r1";
  const vol = "9".repeat(64);
  const body = [
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${runId}\\nMOUNTS: 1 ${vol}\\n' > "$MOCK_DIR/ct/${cid}"`,
    `touch "$MOCK_DIR/vol/${vol}"`,
    `printf 'NAME=x\\nID=${cid}\\nRUN=${runId}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `(abort_started_run "${cid}" "${runId}" "${vol}"); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `grep -q '^stop ' "$MOCK_DIR/calls" 2>/dev/null && echo "STOP_CALLED=yes" || echo "STOP_CALLED=no"`,
  ].join("\n");
  const r = run(tmp, ABORT_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present");
  assert.equal(field(r.stdout, "STOP_CALLED"), "no");
  assert.match(r.stderr, /lacks the live darkforest.profile=scale label/);
});

test("abort_started_run (NEGATIVE): a failed bounded stop is never retried -- exactly ONE stop call, tracking retained", (t) => {
  const tmp = fs.mkdtempSync(path.join(os.tmpdir(), "pglc-abortstopfail-"));
  t.after(() => fs.rmSync(tmp, { recursive: true, force: true }));
  const cid = CID1;
  const runId = "m1-r1";
  const body = [
    `printf 'LABELS: darkforest.m1=1 darkforest.lifecycle=pg darkforest.run=${runId}\\n' > "$MOCK_DIR/ct/${cid}"`,
    `printf 'NAME=x\\nID=${cid}\\nRUN=${runId}\\n' > "$RUN_FILE"`,
    `printf 'DF_PG_URL=x\\n' > "$ENV_FILE"`,
    `touch "$MOCK_DIR/fail_stop"`,
    `(abort_started_run "${cid}" "${runId}" ""); echo "RC=$?"`,
    `[[ -f "$RUN_FILE" ]] && echo "RUNFILE=present" || echo "RUNFILE=absent"`,
    `STOP_N=$(grep -c '^stop ' "$MOCK_DIR/calls" 2>/dev/null || true)`,
    `echo "STOP_N=$STOP_N"`,
  ].join("\n");
  const r = run(tmp, ABORT_FUNCS, body);
  assert.equal(field(r.stdout, "RC"), "2");
  assert.equal(field(r.stdout, "RUNFILE"), "present"); // recovery tracking retained
  assert.equal(field(r.stdout, "STOP_N"), "1");        // SINGLE stop; no retry
  assert.match(r.stderr, /bounded stop.*FAILED/);
});

// --- source pin: the (cid, key) argument order itself -----------------------

test("source pin: container_label reads the LABEL key from $2 and the cid from $1", () => {
  assert.match(
    LIFECYCLE_SRC,
    /container_label\(\) \{ # cid key[^\n]*\n(?:[^\n]*\n){0,2}[^\n]*docker inspect -f "\{\{index \.Config\.Labels \\"\$2\\"\}\}" "\$1"/,
    "container_label must pass the label key as the template argument and the cid as the inspect target",
  );
});
