#!/usr/bin/env bash
# M1 negative controls via SCRATCH SOURCE MUTATION (coordinator review).
# Owned by Worker A.
#
# Why this exists: a control that re-implements the decision inside the test proves nothing about
# the production source. Here we copy the REAL core/memory sources into isolated scratch trees
# under target/ (gitignored; the repo sources are NEVER modified), plant exactly one bug per
# control in the copied source, and run focused probes against those scratch copies.
#
# Evidence model (coordinator directive — a bare nonzero rc is NOT sufficient):
#   * BASELINE: every probe first runs against UNMODIFIED sources in one scratch tree and MUST
#     PASS. This validates each probe and establishes the "unmodified baseline" to compare with.
#   * MUTANT:   exactly one bug is planted in a scratch copy. The scratch copy MUST COMPILE (a
#     generic compiler failure is REJECTED, never counted as a catch), and the single focused
#     probe MUST FAIL on precisely its intended assertion. Because the baseline passes and the
#     mutant differs only by the planted bug, and each mutant tree carries one suite with one
#     test, the failing result is attributable to the mutation and is the intended assertion.
#   * Neither run accepts unexpected/missing/skipped results: the probe suite must appear, the
#     failure must look like an assertion (not a crash), and no ignored/skipped test is allowed.
#
# Controls:
#   1. unchanged-label : the owner no-op is mislabelled  Unchanged -> Claimed   (Decision.scala)
#   2. stale-rev       : the stale-revision check is removed (never Conflicts)  (Decision.scala)
#   3. ownership-write : MemoryStore drops the persisted ownership write        (MemoryStore.scala)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
SCRATCH_ROOT="$ROOT/target/verification/mutation"
CORE_SRC="$ROOT/core/src/main/scala/darkforest/core"
MEM_SRC="$ROOT/memory/src/main/scala/darkforest/memory"

# Explicit, bounded toolchain (coordinator directive): Java 21 + bounded cpu/mem for sbt and tests.
export JAVA_HOME="${JAVA_HOME:-/usr/lib/jvm/java-21-openjdk-amd64}"
export PATH="$JAVA_HOME/bin:$HOME/.sdkman/candidates/sbt/current/bin:$PATH"
export SBT_OPTS="-Xmx1024m -XX:ActiveProcessorCount=2 ${SBT_OPTS:-}"

command -v perl >/dev/null 2>&1 || { echo "mutation-controls: perl is required" >&2; exit 2; }

fail() { echo "mutation-controls: $*" >&2; exit 1; }

# Serialization guard (coordinator directive): the shared build lock is fd 9 over
# project/build.properties. Invoked from ./verify run_laws, fd 9 is already open+locked by the
# caller and inherited here, so we reuse it and must NOT re-open/re-flock (that would deadlock).
# Launched directly, we acquire it ourselves.
BUILD_LOCK="$ROOT/project/build.properties"
if [[ -e /dev/fd/9 ]]; then
  : # fd 9 inherited from run_laws (lock already held): reuse, do not relock.
else
  exec 9<"$BUILD_LOCK"
  flock -w 600 9 || fail "could not acquire build lock on $BUILD_LOCK"
fi

# --- scratch project scaffolding (isolated sbt build; repo sources untouched) -------------------
scaffold() { # dir
  local dir="$1"
  rm -rf "$dir"
  mkdir -p "$dir/project" "$dir/src/main/scala/darkforest/core" \
           "$dir/src/main/scala/darkforest/core/ingest" \
           "$dir/src/main/scala/darkforest/core/management" \
           "$dir/src/main/scala/screen/m4" \
           "$dir/src/main/scala/darkforest/memory" "$dir/src/test/scala/darkforest/mutation"
  cp "$CORE_SRC"/*.scala "$dir/src/main/scala/darkforest/core/"
  # M3 (coordinator-authorized, m3-B-pin): core/Creation.scala imports the canonical ingest
  # validator (darkforest.core.ingest.Validate.isCanonicalUuid), so the scratch tree must also
  # carry the ingest subdir or the copies will not compile. All prior controls/versions unchanged.
  cp "$CORE_SRC"/ingest/*.scala "$dir/src/main/scala/darkforest/core/ingest/"
  # M4-V2 (coordinator-authorized): current production memory/MemoryStore.scala imports
  # darkforest.core.management.{...} (ExplanationRefusal/ExplanationBoundError/DiagnosticKind etc.,
  # all defined in core/.../management/Explanation.scala), and ViewFilter.scala imports +
  # Reads.scala references darkforest.screen.m4.M4Filters (core/src/main/scala/screen/m4/
  # M4Filters.scala, package darkforest.screen.m4, no imports). Without these subpackages every
  # scratch copy (baseline + mutants) fails to compile. Copy the REAL production files verbatim
  # into the matching package paths; probes, plant anchors and all checks unchanged.
  cp "$CORE_SRC"/management/*.scala "$dir/src/main/scala/darkforest/core/management/"
  cp "$ROOT/core/src/main/scala/screen/m4/M4Filters.scala" "$dir/src/main/scala/screen/m4/"
  cp "$MEM_SRC"/*.scala  "$dir/src/main/scala/darkforest/memory/"
  printf 'sbt.version=1.10.7\n' > "$dir/project/build.properties"
  cat > "$dir/build.sbt" <<'SBT'
ThisBuild / scalaVersion := "3.3.6"
name := "mutation-scratch"
libraryDependencies += "org.scalameta" %% "munit" % "1.0.4" % Test
Test / fork := true
Test / javaOptions ++= Seq("-Xmx512m", "-XX:ActiveProcessorCount=2")
Test / parallelExecution := false
SBT
}

# Strip ANSI colour so the log can be grepped reliably.
deansi() { sed 's/\x1b\[[0-9;]*m//g' "$1"; }

# Write one focused probe into a scratch tree. The SAME probe text is used for the baseline and
# for the corresponding mutant, so the only difference between the two runs is the planted bug.
write_probe() { # dir which
  local dir="$1" which="$2"
  local out="$dir/src/test/scala/darkforest/mutation"
  mkdir -p "$out"
  case "$which" in
    unchanged-label)
      cat > "$out/UnchangedLabelProbe.scala" <<'PROBE'
package darkforest.mutation

import darkforest.core.*
import darkforest.memory.MemoryStore

// Mirrors the ScenarioConformanceSpec "owner re-claim ... no-op Unchanged" law (memory interpreter).
class UnchangedLabelProbe extends munit.FunSuite:
  test("owner re-claim at the current revision is a no-op Unchanged") {
    val forest = SyntheticSeed.forestId
    val target = SyntheticSeed.targetConv
    val ana = SyntheticSeed.ana
    val seededRev = SyntheticSeed.targetRev
    val store = MemoryStore(initialConversations = SyntheticSeed.conversations)
    store.submit(Command(forest, ana, CommandId("first"), target, Intent.Claim(seededRev)))
    val again = store.submit(Command(forest, ana, CommandId("again"), target, Intent.Claim(seededRev + 1)))
    assertEquals(again.reply, Reply.Unchanged(seededRev + 1): Reply)
  }
PROBE
      ;;
    stale-rev)
      cat > "$out/StaleRevProbe.scala" <<'PROBE'
package darkforest.mutation

import darkforest.core.*
import darkforest.memory.MemoryStore

// Mirrors the ScenarioConformanceSpec "stale observed revision conflicts" law (memory interpreter).
class StaleRevProbe extends munit.FunSuite:
  test("stale observed revision conflicts with the fresh authorized view") {
    val forest = SyntheticSeed.forestId
    val target = SyntheticSeed.targetConv
    val ana = SyntheticSeed.ana
    val ben = SyntheticSeed.ben
    val seededRev = SyntheticSeed.targetRev
    val store = MemoryStore(initialConversations = SyntheticSeed.conversations)
    store.submit(Command(forest, ana, CommandId("win"), target, Intent.Claim(seededRev)))
    val stale = store.submit(Command(forest, ben, CommandId("stale"), target, Intent.Claim(seededRev)))
    assertEquals(stale.reply, Reply.Conflict(Ownership.Owned(ana), seededRev + 1): Reply)
  }
PROBE
      ;;
    ownership-write)
      cat > "$out/OwnershipWriteProbe.scala" <<'PROBE'
package darkforest.mutation

import darkforest.core.*
import darkforest.memory.MemoryStore

// Mirrors the ScenarioConformanceSpec "fresh claim ... confirmed by lookup" law (memory interpreter).
class OwnershipWriteProbe extends munit.FunSuite:
  test("fresh claim persists ownership (confirmed by lookup) and advances head") {
    val forest = SyntheticSeed.forestId
    val target = SyntheticSeed.targetConv
    val ana = SyntheticSeed.ana
    val seededRev = SyntheticSeed.targetRev
    val store = MemoryStore(initialConversations = SyntheticSeed.conversations)
    val out = store.submit(Command(forest, ana, CommandId("fresh"), target, Intent.Claim(seededRev)))
    assertEquals(out.reply, Reply.Claimed(seededRev + 1): Reply)
    assertEquals(store.lookup(ana, target).map(_.ownership), Some(Ownership.Owned(ana): Ownership))
    assertEquals(store.head(forest), 1L)
  }
PROBE
      ;;
    *) fail "unknown probe: $which" ;;
  esac
}

# Plant one literal mutation; guard against a silent no-op (anchor must exist, then be gone).
plant() { # file anchor replacement
  local file="$1" anchor="$2" repl="$3"
  grep -qF "$anchor" "$file" || fail "mutation anchor not present in $file: $anchor"
  perl -pi -e "s/\Q$anchor\E/$repl/g" "$file"
  if grep -qF "$anchor" "$file"; then fail "mutation did not apply (anchor still present) in $file"; fi
}

# BASELINE: the probes on UNMODIFIED sources must all pass, run, and skip nothing.
baseline_pass() { # dir
  local dir="$1" rc=0
  (cd "$dir" && sbt -batch test) > "$dir/test.log" 2>&1 || rc=$?
  if [[ $rc -ne 0 ]]; then
    echo "mutation-controls: BASELINE BROKEN — probes fail on UNMODIFIED sources ($dir/test.log):" >&2
    tail -n 30 "$dir/test.log" >&2
    return 1
  fi
  local clean; clean="$(deansi "$dir/test.log")"
  local p
  for p in UnchangedLabelProbe StaleRevProbe OwnershipWriteProbe; do
    grep -qF "$p" <<<"$clean" \
      || { echo "mutation-controls: BASELINE — probe suite '$p' did not run" >&2; return 1; }
  done
  if grep -qiE "ignored|skipped" <<<"$clean"; then
    echo "mutation-controls: BASELINE reports ignored/skipped tests" >&2; return 1
  fi
  echo "mutation-controls: baseline — all 3 probes pass on unmodified sources"
  return 0
}

# MUTANT: must compile, then the single focused probe must fail on its intended assertion.
mutant_caught() { # name dir suiteClass
  local name="$1" dir="$2" suite="$3"
  # Phase 1 — the mutant MUST compile; a generic compiler failure is rejected, not counted.
  if ! (cd "$dir" && sbt -batch "Test/compile") > "$dir/compile.log" 2>&1; then
    echo "mutation-controls: REJECTED '$name' — scratch mutant failed to compile (generic compiler failure):" >&2
    tail -n 30 "$dir/compile.log" >&2
    return 1
  fi
  # Phase 2 — the intended assertion MUST fail against the mutant.
  local rc=0
  (cd "$dir" && sbt -batch test) > "$dir/test.log" 2>&1 || rc=$?
  if [[ $rc -eq 0 ]]; then
    echo "mutation-controls: NOT CAUGHT '$name' — the intended assertion passed against the mutant" >&2
    return 1
  fi
  local clean; clean="$(deansi "$dir/test.log")"
  # The focused probe suite must have run (single-suite tree => the failing test is the probe's).
  if ! grep -qF "$suite" <<<"$clean"; then
    echo "mutation-controls: REJECTED '$name' — probe suite '$suite' not visible in the fresh results:" >&2
    tail -n 30 "$dir/test.log" >&2
    return 1
  fi
  # The failure must be an assertion failure, not a generic crash/compile error.
  if ! grep -qE "ComparisonFailures|AssertionError|values are not the same|assertion failed|did not equal|is not equal to" <<<"$clean"; then
    echo "mutation-controls: REJECTED '$name' — failure does not look like the intended assertion:" >&2
    tail -n 30 "$dir/test.log" >&2
    return 1
  fi
  # No skipped/ignored results in the mutant run.
  if grep -qiE "ignored|skipped" <<<"$clean"; then
    echo "mutation-controls: REJECTED '$name' — mutant run reports ignored/skipped tests" >&2
    return 1
  fi
  echo "mutation-controls: caught '$name' — intended assertion failed against the mutant ($dir/test.log)"
  return 0
}

mkdir -p "$SCRATCH_ROOT"
OVERALL=0

# --- BASELINE: one tree carrying all three probes on UNMODIFIED sources; must pass --------------
base="$SCRATCH_ROOT/baseline"; scaffold "$base"
write_probe "$base" unchanged-label
write_probe "$base" stale-rev
write_probe "$base" ownership-write
baseline_pass "$base" || OVERALL=1

# --- control 1: mislabel the owner no-op (Unchanged -> Claimed) in Decision.scala ---------------
dir="$SCRATCH_ROOT/unchanged-label"; scaffold "$dir"
write_probe "$dir" unchanged-label
plant "$dir/src/main/scala/darkforest/core/Decision.scala" \
      'Reply.Unchanged(before.claimRev)' 'Reply.Claimed(before.claimRev)'
mutant_caught "unchanged-label" "$dir" "UnchangedLabelProbe" || OVERALL=1

# --- control 2: remove the stale-revision check in Decision.scala ------------------------------
dir="$SCRATCH_ROOT/stale-rev"; scaffold "$dir"
write_probe "$dir" stale-rev
plant "$dir/src/main/scala/darkforest/core/Decision.scala" \
      'observedRev != before.claimRev' 'false'
mutant_caught "stale-rev" "$dir" "StaleRevProbe" || OVERALL=1

# --- control 3: drop the persisted ownership write in MemoryStore.scala ------------------------
dir="$SCRATCH_ROOT/ownership-write"; scaffold "$dir"
write_probe "$dir" ownership-write
plant "$dir/src/main/scala/darkforest/memory/MemoryStore.scala" \
      'conversations(command.conversationId) = stored' 'val _ = stored'
mutant_caught "ownership-write" "$dir" "OwnershipWriteProbe" || OVERALL=1

if [[ $OVERALL -ne 0 ]]; then
  echo "mutation-controls: one or more negative controls were not caught (see above)" >&2
  exit 1
fi
echo "mutation-controls: baseline passes on unmodified sources; all 3 negative controls caught (scratch copies; repo sources unmodified)"