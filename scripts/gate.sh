#!/usr/bin/env bash
#
# gate.sh — the canonical Gate A command.
#
#   ./scripts/gate.sh                             # 1 cycle
#   ./scripts/gate.sh 5                           # 5 consecutive cycles
#   ./scripts/gate.sh 5 --strict                  # also FAIL (not warn) if another build actor is active in this checkout
#   ./scripts/gate.sh 1 --with-workstation-browser # also run the full browser suite under the same lock
#
# One cycle is three BARE gradle invocations:
#     ./gradlew clean      → must exit 0
#     ./gradlew build      → must exit 0   (clean-state build)
#     ./gradlew build      → must exit 0   (incremental build)
#
# Both `build` invocations EXCLUDE the browser suite (GATE_BUILD_BROWSER_ARGS below:
# `-x :tests:browser-tests:test -x :tests:browser-tests:verifyTestsExecuted`, the
# same pair CI's gate job uses for the integration module, plus an explicit
# `:tests:browser-tests:testClasses` so the suite still COMPILES). Owner ruling
# 2026-10-09: the default local Gate A runs everything after a merge EXCEPT the
# browser suite, whose only default full run is CI on `next` (DEVELOPMENT.md §9.0,
# §9.4); `--with-workstation-browser` optionally appends the full browser suite
# after the Gate A stages under the same verification lock and process owner. Every
# other test task `build` carries still runs here — the unit and integration
# suites, scripting's breachSuite, web's editorJsTest, every coverage floor.
#
# After the cycles, three extra stages:
#   1. buildSrc guard tests (Gradle TestKit) — a consumer build only builds
#      buildSrc through its JAR (verified: `build --dry-run` stops at
#      :buildSrc:jar), so its test task NEVER runs automatically; the gate is
#      what makes the COVERAGE_FLOORS / -Pkover.off guard falsifiable on
#      every quality pass (012/F6). Failures are crash-classified like every
#      other stage (013/F3); the tests are forced to execute via cleanTest
#      (013/F4). The stage is ATTEMPTED even when the preflight says
#      offline — a warm TestKit cache passes offline. The fail-soft skip is
#      earned only by a dependency-resolution failure while genuinely
#      offline, evidenced in the stage log OR the JUnit XML results (Gradle's
#      default SHORT console format never prints the exception message where
#      the probes' resolution errors live — 018/F1), with no other genuine
#      test failure among the results (018/F2); a tooling crash classifies as
#      no-verdict BEFORE any skip (018/F2). Skipped stages are counted and
#      named in the summary (014/F4). The verdict branches live in
#      scripts/lib/gate-stages.sh so they are drivable by fixtures.
#   2. the security-assurance stage (#217, record §10.2 / P1): the entry
#      inventory, the public contract, the isolated-permission witness and the
#      packaged-seam check, run on their own with their own log and verdict
#      line. A class that did not run — no result file, zero tests, a skip —
#      fails the stage (DEVELOPMENT.md §10.2).
#   3. scripts/vuln-scan.sh (OSV-Scanner over the committed lockfiles). It
#      fails the gate on real findings and warns without failing when the
#      network is unreachable (fail-soft by design).
#   4. the docs audit (scripts/docs-audit.sh) over docs/ AND the served manual,
#      which `:modules:mcp-server:docsExport` renders first (242a). CI runs the
#      same pair after its build; a gate without it passed 3da4920a while CI
#      went red on it (2026-09-26) — the stage exists so the two verdicts agree.
#
# The incremental pass is deliberate: it has its own failure history, and a gate
# that only ever runs from clean never exercises the path developers use most.
#
# ---------------------------------------------------------------------------
# WHY THIS SCRIPT EXISTS — three rules it enforces that prose could not
# ---------------------------------------------------------------------------
#
# 1. NO PIPES ON GRADLE. Every gradle invocation writes to a log FILE and its
#    exit code is captured immediately into a variable. A pipeline's exit status
#    is its LAST command's, so `./gradlew build | tail` reports tail's success
#    and a failed build sails through as green. Worse, a reader that exits early
#    SIGPIPEs gradle mid-task. Both have already happened on this project.
#
# 2. HOW IT ENDED, NOT JUST WHETHER IT ENDED. A tooling crash (a killed worker,
#    a corrupted result store) is neither pass nor fail — it is "no verdict", and
#    reporting it as either is the mistake. The summary distinguishes them.
#
# 3. ONE BUILD ACTOR PER WORKING TREE. Concurrent gradle invocations against one
#    checkout corrupt each other: actor B's `clean` deletes files actor A is
#    mid-write on, producing vanished/truncated files in unrelated subsystems
#    (test-result stores, ktlint caches, compiled classes, packaged jars). Those
#    failures look like product bugs and are not. This script detects other build
#    actors before starting and says so.
#
# Exit code: 0 only if every invocation of every cycle exited 0.

set -u

CYCLES=1
STRICT=""
WITH_WORKSTATION_BROWSER=0
for arg in "$@"; do
  [ "$arg" = "--with-workstation-browser" ] && WITH_WORKSTATION_BROWSER=1
done
gate_early_exit() {
  local code="$1"
  [ "$WITH_WORKSTATION_BROWSER" -eq 0 ] || echo "WORKSTATION GATE FAIL — Gate A exited $code"
  exit "$code"
}
cycles_seen=0
for arg in "$@"; do
  case "$arg" in
    --strict) STRICT="--strict" ;;
    --with-workstation-browser) ;;
    *)
      if [ "$cycles_seen" -eq 0 ] && [[ "$arg" =~ ^0*([1-9][0-9]*)$ ]]; then
        digits=${BASH_REMATCH[1]}
        CYCLES=$((10#$digits))
        # Bash arithmetic wraps. Both the cycle count and the three-invocation
        # summary must fit, and decimal round-tripping detects wrapped inputs.
        if [[ $CYCLES != "$digits" ]] || (( CYCLES > 9223372036854775807 / 3 )); then
          echo "gate: cycle count exceeds the range of the invocation counter" >&2
          gate_early_exit 2
        fi
        cycles_seen=1
      else
        echo "usage: $0 [cycles] [--strict] [--with-workstation-browser]" >&2
        gate_early_exit 2
      fi
      ;;
  esac
done
cd "$(dirname "$0")/.." || gate_early_exit 2
ROOT="$PWD"
# Refuse a duplicate writer before clearing this checkout's evidence.
source "$ROOT/scripts/lib/verification-lock.sh"
read -r -a GATE_EXTRA_ARGS <<< "${GATE_GRADLE_ARGS:-}"
verification::check_gradle_args "${GATE_EXTRA_ARGS[@]}" || gate_early_exit 2
verification::lock gate "$ROOT" || gate_early_exit $?
verification::isolate_relay || gate_early_exit $?
LOGDIR="$ROOT/.gate-logs"
rm -rf "$LOGDIR"; mkdir -p "$LOGDIR"

echo "=============================================================="
echo " Gate A — $CYCLES cycle(s)   |   $(date '+%Y-%m-%d %H:%M:%S %z')"
echo " logs: $LOGDIR"
if [ "$WITH_WORKSTATION_BROWSER" -eq 1 ]; then
  echo " browser suite: EXCLUDED from the build cycles; full workstation browser run follows under the same lock (--with-workstation-browser)"
else
  echo " browser suite: EXCLUDED from the build cycles — CI on next is its only full run (owner ruling 2026-10-09)"
fi
echo "=============================================================="
# Test temp files (#983, DEVELOPMENT.md §9.7), AFTER the lock: empty this checkout's test
# temp root and sweep the shared temp directory (VERIFICATION_TMP_SWEEP: real by default,
# dry-run lists the shared part only). One summary line; a failure never fails the gate.
if [ -r "$ROOT/scripts/lib/temp-hygiene.sh" ] && source "$ROOT/scripts/lib/temp-hygiene.sh"; then
  th::step "$ROOT" "$LOGDIR/temp-hygiene.txt"
else
  echo "temp-hygiene: WARNING scripts/lib/temp-hygiene.sh could not be loaded; nothing removed" >&2
fi

# ---- rule 3: other build actors -------------------------------------------
foreign=0
while read -r pid; do
  cwd=$(readlink -e "/proc/$pid/cwd") || continue
  if [[ $cwd == "$ROOT" || $cwd == "$ROOT/"* ]]; then
    [[ $cwd != "$ROOT/.claude/worktrees/"* ]] || continue
    foreign=$((foreign+1))
  fi
done < <(pgrep -f 'GradleWrapperMain|GradleDaemon|KotlinCompileDaemon' || true)
if [ "${foreign:-0}" -gt 0 ]; then
  echo
  echo "  !! $foreign gradle/kotlin JVM(s) already running."
  echo "     Gate results are only trustworthy when this tree has ONE build actor."
  echo "     Idle daemons are usually harmless; an ACTIVE build in this tree is not."
  if [ "$STRICT" = "--strict" ]; then
    echo "     --strict given → refusing to run." >&2
    gate_early_exit 3
  fi
  echo "     (pass --strict to make this fatal)"
  echo
fi

# GATE_GRADLE_ARGS: extra Gradle arguments appended to every invocation — the
# per-run knobs of DEVELOPMENT.md §9.5 (`-Pdp.test.forks=6 -Pdp.test.forks.e2e=4
# --max-workers=12` is the single-gate profile for a box running ONE gate). Only
# `-P` reaches the project properties: `-D` system properties and
# ORG_GRADLE_PROJECT_* env vars lose to the repo's gradle.properties (measured
# 2026-09-19). Word-split on purpose; quote nothing that needs a space.
# The gate also appends its own -Pdp.test.forks.e2e= argument for the integration
# suite (below, #974) and, when the machine has the memory for the wide tier (#1165),
# its own -Pdp.test.forks= and --max-workers= — each one unless an argument here
# already sets it: a value in GATE_GRADLE_ARGS beats the gate's automatic choice, one
# argument at a time.
# (`-Pdp.browser.ciPatience=true` is no longer appended: the browser suite does not
# run in this gate; pregate.sh still passes it for the browser classes it selects.)
[ "${#GATE_EXTRA_ARGS[@]}" -gt 0 ] && echo " gradle args: ${GATE_EXTRA_ARGS[*]}"

# The browser suite is CI's (owner ruling 2026-10-09, header above). Excluding the
# module's `test` alone would leave its zero-test guard red (it depends on `test` and
# counts result files), so the guard is excluded with it. `-x` also drops every task
# only `test` needed — the module's compileTestKotlin among them (measured by
# `build --dry-run`, 2026-10-09) — so `testClasses` is requested explicitly: a browser
# test that no longer compiles is still red here. Lint and the floor-less koverVerify
# of the module stay in `build` on their own.
GATE_BUILD_BROWSER_ARGS=(-x :tests:browser-tests:test -x :tests:browser-tests:verifyTestsExecuted :tests:browser-tests:testClasses)

# The security-assurance task is never up to date, and Kover's verification pulls it into every
# `build`. Its four classes already run in the clean build's integration suite, and the stage below
# runs them again alone; two more runs inside the two builds proved nothing new.
GATE_BUILD_ARGS=("${GATE_BUILD_BROWSER_ARGS[@]}" -x :tests:integration-tests:securityAssuranceTest)

run_stage() { # run_stage <out_rc_var> <allow_relay_reuse:0|1> <logfile> <args...>
  local out_var="$1" allow_relay="$2" log="$3" rc=0 relay_flag; shift 3
  relay_flag="-Pdp.relay.allowUpToDate=false"
  [ "$allow_relay" -eq 1 ] && relay_flag="-Pdp.relay.allowUpToDate=true"
  # The invocation's start marker (<log>.started): a HotSpot report not older than it is
  # this invocation's (#773, gate_crash_reports). A marker that cannot be written leaves
  # the crash lines unattributed; it never changes the invocation's exit.
  : > "$log.started"
  verification::run_stage ./gradlew "$@" "${GATE_EXTRA_ARGS[@]}" "$relay_flag" --no-build-cache > "$log" 2>&1 || rc=$?
  verification::require_stage_owner "$rc" "$log"
  # Classified NOW (<log>.crashclass, #132): the next invocation rewrites the JUnit XML that
  # tells a test's own EOFException from a tooling crash.
  gate_after_invocation "$rc" "$log" "$ROOT/modules" "$ROOT/tests" "$ROOT/buildSrc" > /dev/null 2>&1 || true
  printf -v "$out_var" '%s' "$rc"
}

# run_stage with a script beside the Gradle invocation. Both run inside ONE owned stage: the
# workstation ends a stage by killing whatever is still alive in it, so two stages cannot overlap.
# Each side's exit is read from its own file; a side that left none did not finish.
run_stage_beside() { # run_stage_beside <gradle_rc_var> <side_rc_var> <gradle log> <side log> <side script> <gradle args...>
  local out_var="$1" side_var="$2" log="$3" side_log="$4" side="$5" rc=0 gradle_rc side_rc; shift 5
  : > "$log.started"
  rm -f "$log.rc" "$side_log.rc"
  verification::run_stage bash -c '
    log=$1 side_log=$2 side=$3; shift 3
    "$side" --self-test > "$side_log" 2>&1 & side_pid=$!
    rc=0; ./gradlew "$@" > "$log" 2>&1 || rc=$?; echo "$rc" > "$log.rc"
    rc=0; wait "$side_pid" || rc=$?; echo "$rc" > "$side_log.rc"
  ' run_stage_beside "$log" "$side_log" "$side" "$@" "${GATE_EXTRA_ARGS[@]}" -Pdp.relay.allowUpToDate=false --no-build-cache || rc=$?
  verification::require_stage_owner "$rc" "$log"
  gradle_rc="$(cat "$log.rc" 2>/dev/null)"; side_rc="$(cat "$side_log.rc" 2>/dev/null)"
  # The stage's own failure (a worker it had to kill) is never hidden behind two zeros.
  [ "$rc" -eq 0 ] || [ "${gradle_rc:-1}" -ne 0 ] || gradle_rc="$rc"
  printf -v "$out_var" '%s' "${gradle_rc:-125}"
  printf -v "$side_var" '%s' "${side_rc:-125}"
  gate_after_invocation "${!out_var}" "$log" "$ROOT/modules" "$ROOT/tests" "$ROOT/buildSrc" > /dev/null 2>&1 || true
}

# A crash is not a test failure — gate_crashed() detects the signatures we
# have actually seen (scripts/lib/gate-stages.sh, shared with the buildSrc
# stage below); it answers from the class run() stored right after the
# invocation, since a crash word a test reported in its JUnit XML is a test
# failure and the next invocation rewrites that XML (#132).
# gate_crash_explain() then names a crashed test JVM's HotSpot report
# (module, path, signal and frame lines only) or says why there is none
# (#773, DEVELOPMENT.md §9.4) — the same helper pregate.sh calls.

fails=0; crashes=0; skips=0

# Stage verdict branches shared with the buildSrc stage below (018/F1+F2):
# sourced so the branches are drivable by fixtures without running the gate.
source "$ROOT/scripts/lib/gate-stages.sh"

# The gate's own parallelism (#974, #1165): the gate picks
# its own -Pdp.test.forks.e2e= for :tests:integration-tests unless GATE_GRADLE_ARGS
# already pins one. Four forks need memory: when MemAvailable at this point is below the
# floor (GATE_E2E_MEM_FLOOR_MB, default derived from the #974 run — see gate-stages.sh)
# the gate runs the repository default and says so in a header line: a short machine
# gives a slower gate, never a red one. At or above the wide floor (GATE_WIDE_MEM_FLOOR_MB,
# default derived from the #1165 run) it gives the integration suite eight forks and
# also appends -Pdp.test.forks= and --max-workers=, each unless the caller pinned it.
# The function prints one argument per line; each line becomes its OWN array element —
# a command substitution appended whole would hand Gradle one argument with newlines.
mem_avail="$(awk '/^MemAvailable:/{print int($2/1024); exit}' /proc/meminfo 2>/dev/null)"
mapfile -t parallel_args < <(gate_parallel_args "$mem_avail" "$(gate_e2e_mem_floor_mb)" "$(gate_wide_mem_floor_mb)" "${GATE_E2E_FORKS:-}" "${GATE_EXTRA_ARGS[@]}")
for parallel_arg in "${parallel_args[@]}"; do
  [ -n "$parallel_arg" ] && GATE_EXTRA_ARGS+=("$parallel_arg")
done

for ((i=1; i<=CYCLES; i++)); do
  run_stage c 0 "$LOGDIR/cycle${i}-1-clean.log" clean
  run_stage b 0 "$LOGDIR/cycle${i}-2-build.log" build "${GATE_BUILD_ARGS[@]}"
  relay_reuse=0
  [ "$c" -eq 0 ] && [ "$b" -eq 0 ] && relay_reuse=1
  run_stage n "$relay_reuse" "$LOGDIR/cycle${i}-3-incremental.log" build "${GATE_BUILD_ARGS[@]}"

  status="PASS"
  for pair in "clean:$c:1-clean" "build:$b:2-build" "incremental:$n:3-incremental"; do
    code="${pair#*:}"; code="${code%%:*}"
    name="${pair%%:*}"; logf="$LOGDIR/cycle${i}-${pair##*:}.log"
    if [ "$code" -ne 0 ]; then
      fails=$((fails + 1)); status="FAIL"
      if gate_crashed "$logf"; then
        crashes=$((crashes + 1))
        echo "  cycle $i  $name  EXIT=$code  ** TOOLING CRASH — no verdict, not a test failure **"
        gate_crash_word "$logf" | sed 's/^/        /'
        gate_crash_explain "$logf" "$logf.started" "$ROOT" | sed 's/^/        /'
      else
        echo "  cycle $i  $name  EXIT=$code  (genuine failure)"
      fi
      gate_crash_note "$logf" | sed 's/^/        /'
      echo "        log: $logf"
    fi
  done

  # The two trees test-recount.sh reads, and EVERY test task's directory — `breachSuite` writes
  # test-results/breachSuite/, which the old `test-results/test/` pattern left out (#297). Walking
  # modules/ and tests/ only also keeps out lane worktrees, which live at .claude/worktrees/<lane>
  # INSIDE the repo and whose build/test-results would otherwise be counted as this tree's.
  tests=$(find modules tests -path '*/build/test-results/*/TEST-*.xml' -print 2>/dev/null | wc -l | tr -d ' ')
  echo "  cycle $i  clean=$c build=$b incremental=$n  results=${tests} file(s)  → $status"
done

# ---- buildSrc guard tests (012/F6; 013/F3/F4/F6; 014/F4) ----------------------
# The convention-plugin guards (COVERAGE_FLOORS fail-loud, -Pkover.off skip)
# live in buildSrc, and a main build never executes buildSrc:test — only its
# jar. Run them here so every gate pass exercises them. Same no-pipe rule:
# routed through run() and classified by gate_crashed()/gate_classify_buildsrc
# (scripts/lib/gate-stages.sh) like every other stage
# (013/F3 — the old inline form reported an OOM-killed daemon as a genuine
# failure with the re-run advice suppressed).
#
# cleanTest (013/F4): the gate's `clean` never touches buildSrc (separate
# included build), so a bare `test` is UP-TO-DATE on an unchanged tree and
# the stage would print PASS having executed nothing. cleanTest deletes the
# task's outputs, forcing the guards to RUN on every gate pass; the catalog
# CONTENT is also declared a test input in buildSrc/build.gradle.kts, so a
# bare `:buildSrc:test` re-executes on a libs.versions.toml edit too.
# Task paths from the root apply gradle/verification-metadata.xml (#740);
# `-p buildSrc` makes a separate root build with no verification metadata.
#
# Offline (013/F6 → 014/F4 → 018/F1+F2): the stage is ATTEMPTED regardless
# of the network preflight — the old classification-only skip left the guard
# unexercised whenever the preflight said offline, even with a WARM TestKit
# cache that would have passed offline, and a slow-but-online box (double
# curl-28 → "offline") silently lost the guard too. The TestKit probes
# resolve real dependencies from Maven Central only when their cache is
# cold, so the fail-soft skip is earned ONLY by a resolution failure —
# evidenced in the stage log OR the JUnit XML results, because Gradle's
# default SHORT console format never prints the exception message where the
# probes' resolution errors live (018/F1) — with NO other genuine test
# failure among the results, while the preflight says offline (018/F2); a
# crash classifies as no-verdict BEFORE the skip is considered (018/F2). A
# resolution failure on any other preflight verdict fails the gate loudly
# (consistent with vuln-scan: online-but-unreachable fails, never silently
# skips). A PASS line therefore never hides an unrun guard; skips are
# counted and named. The branches live in gate_classify_buildsrc
# (scripts/lib/gate-stages.sh) and are fixture-driven per release round.
#
# Lint (#724): the root `build` never lints buildSrc, so the same invocation runs
# its ktlintCheck and detekt, with --continue so a lint finding and a test
# failure both report. A lint finding is never a resolution failure: when the
# log carries ktlint's or detekt's finding line, the offline skip does not apply.
source "$ROOT/scripts/lib/scan-tools.sh"

echo
bnet="$(scan_tools_classify_network gate https://repo.maven.apache.org/maven2/)"
# The pregate self-test starts no JVM and shares no file with buildSrc, so it runs beside it;
# its verdict is read in its own section below.
run_stage_beside btest stest "$LOGDIR/buildsrc-test.log" "$LOGDIR/pregate-selftest.log" ./scripts/pregate.sh \
  :buildSrc:cleanTest :buildSrc:test :buildSrc:ktlintCheck :buildSrc:detekt --continue
bverdict="$(gate_classify_buildsrc "$btest" "$LOGDIR/buildsrc-test.log" "$ROOT/buildSrc/build/test-results/test" "$bnet")"
if [ "$bverdict" = skip ] \
  && grep -qE 'KtLint found code style violations|Analysis failed with [0-9]+ weighted issues' "$LOGDIR/buildsrc-test.log"; then
  bverdict=fail
fi
case "$bverdict" in
  pass)
    echo "  buildSrc tests  PASS — COVERAGE_FLOORS / -Pkover.off guards able to fail and to pass; ktlintCheck + detekt clean"
    ;;
  crash)
    fails=$((fails + 1)); crashes=$((crashes + 1))
    echo "  buildSrc tests  EXIT=$btest  ** TOOLING CRASH — no verdict, not a test failure **"
    gate_crash_word "$LOGDIR/buildsrc-test.log" | sed 's/^/        /'
    gate_crash_explain "$LOGDIR/buildsrc-test.log" "$LOGDIR/buildsrc-test.log.started" "$ROOT" | sed 's/^/        /'
    ;;
  skip)
    skips=$((skips + 1))
    echo "  buildSrc tests  SKIPPED — dependency resolution failed (log or JUnit XML evidence) and the network preflight says offline, with no other genuine test failure (cold TestKit cache; fail-soft by design — re-run online). log: $LOGDIR/buildsrc-test.log"
    ;;
  fail)
    fails=$((fails + 1))
    echo "  buildSrc tests  EXIT=$btest  (genuine failure — a test, ktlintCheck or detekt; log: $LOGDIR/buildsrc-test.log)"
    ;;
esac
[ "$bverdict" = pass ] || gate_crash_note "$LOGDIR/buildsrc-test.log" | sed 's/^/        /'

# ---- wrapper safety self-test (#485) ------------------------------------------
# The checkout lock, pregate planner and evidence guards: fixture wrappers with
# a recording Gradle stand-in and their own cache dir, so no JVM starts and the
# gate's checkout stays independent. No crash class: a non-zero exit is a FAIL.
echo
if [ "$stest" -eq 0 ]; then
  echo "  pregate self-test  PASS — checkout, floor, planner and evidence guards (log: $LOGDIR/pregate-selftest.log)"
else
  fails=$((fails + 1))
  echo "  pregate self-test  EXIT=$stest  (log: $LOGDIR/pregate-selftest.log)"
  grep -E 'FAIL' "$LOGDIR/pregate-selftest.log" | head -n 5 | sed 's/^/             /' || true
fi

# ---- security assurance (#217; record §10.2, owner decision P1) ---------------------
# The local merge gate is the enforcement point (P1: direct push), so the security
# aggregate is a stage of it, with a verdict line of its own rather than four classes
# lost among the build's thousands. The build above already ran these classes; this
# stage runs them again ALONE and FORCED (the securityAssuranceTest task carries
# `outputs.upToDateWhen { false }` — the old inline `test --rerun --tests` form is gone:
# it pointed the cycle's own test task at the cycle's own results directory, and Gradle
# replaced ~500 result files with the four classes' — #345: a cycle with a genuine
# integration failure recounted failures=0), and reads the verdict from the JUnit XML,
# never from the exit code (§9.4). A class with no result file, zero tests or a skip
# FAILS the stage — a missing report is non-passing, not neutral (record §10.2). The
# four classes are named in the task (tests/integration-tests/build.gradle.kts); this
# list is what the VERDICT asserts, so a class that stops producing a report fails here
# by name. CI re-runs the same classes cold in `integration`.
echo
SEC_CLASSES=(EntryInventoryE2eTest PublicContractE2eTest PermissionSeamE2eTest PackagedResolverTest)
SEC_RESULTS="$ROOT/tests/integration-tests/build/test-results/securityAssuranceTest"
SEC_MARKER="$LOGDIR/security-assurance.marker"
if ! rm -rf "$SEC_RESULTS" || [ -e "$SEC_RESULTS" ] || ! touch "$SEC_MARKER"; then
  fails=$((fails + 1))
  echo "  security-assurance  EXIT=1  (could not clear prior result directory $SEC_RESULTS before run)"
else
  run_stage sec 0 "$LOGDIR/security-assurance.log" :tests:integration-tests:securityAssuranceTest
  sec_py_rc=0
  sec_verdict="$(python3 - "$SEC_RESULTS" "$SEC_MARKER" "${SEC_CLASSES[@]}" <<'SECPY'
import os, sys, xml.etree.ElementTree as ET
results, marker, classes = sys.argv[1], sys.argv[2], sys.argv[3:]
marker_mtime = os.path.getmtime(marker)
tests, problems = 0, []
for c in classes:
    path = os.path.join(results, f"TEST-co.datapipelines.integration.{c}.xml")
    if not os.path.exists(path):
        problems.append(f"{c}: no result file")
        continue
    if os.path.getmtime(path) < marker_mtime:
        problems.append(f"{c}: stale result file")
        continue
    r = ET.parse(path).getroot()
    n, f, e, s = (int(r.get(k, "0")) for k in ("tests", "failures", "errors", "skipped"))
    tests += n
    if n == 0:
        problems.append(f"{c}: zero tests")
    if f or e:
        problems.append(f"{c}: {f} failed, {e} errors")
    if s:
        problems.append(f"{c}: {s} skipped")
print(("PASS " + str(tests)) if not problems else ("FAIL " + "; ".join(problems)))
SECPY
)" || sec_py_rc=$?
  if [ "$sec_py_rc" -ne 0 ]; then
    sec_verdict="FAIL security-assurance XML verification exited $sec_py_rc"
  fi
  if [ "$sec" -eq 0 ] && [[ "$sec_verdict" == PASS* ]]; then
    echo "  security-assurance  PASS — ${#SEC_CLASSES[@]} classes, ${sec_verdict#PASS } tests (entry inventory, public contract, isolated-permission witness, packaged seam)"
  else
    fails=$((fails + 1))
    if [ "$sec" -ne 0 ] && gate_crashed "$LOGDIR/security-assurance.log"; then
      crashes=$((crashes + 1))
      echo "  security-assurance  EXIT=$sec  ** TOOLING CRASH — no verdict, not a test failure **"
      gate_crash_explain "$LOGDIR/security-assurance.log" "$LOGDIR/security-assurance.log.started" "$ROOT" | sed 's/^/        /'
    else
      sec_detail="${sec_verdict#FAIL }"
      [ "$sec_detail" != "$sec_verdict" ] || sec_detail="gradle exited $sec after writing XML"
      echo "  security-assurance  EXIT=$sec  (${sec_detail}; log: $LOGDIR/security-assurance.log)"
    fi
  fi
fi

# ---- dependency vulnerability scan (OSV-Scanner) -----------------------------
# Scans the committed lockfiles (DEVELOPMENT.md §10.2). Needs network: when
# osv.dev is genuinely unreachable the script exits $SCAN_EXIT_OFFLINE (200,
# defined once in scripts/lib/scan-tools.sh, sourced above) — branched on
# AFTER the exit-code check. Fail-soft BY DESIGN: an offline laptop must not
# fail the gate. Findings exit 1 and scan errors / broken environments exit 2;
# both fail the gate (012/F1: vuln-scan's exit codes are its OWN contract,
# never osv-scanner's propagated raw). The pre-009 grep for a magic log
# string is gone: wording drift would have converted an offline skip into an
# affirmative PASS.
echo
scan=0
verification::run_stage ./scripts/vuln-scan.sh > "$LOGDIR/vuln-scan.log" 2>&1 || scan=$?
verification::require_stage_owner "$scan" "$LOGDIR/vuln-scan.log"
if [ "$scan" -eq 0 ]; then
  echo "  vuln-scan  PASS — no known vulnerabilities in the committed lockfiles"
elif [ "$scan" -eq "$SCAN_EXIT_OFFLINE" ]; then
  skips=$((skips + 1))
  # #193: a skip is a VERDICT THE ORCHESTRATOR MUST READ, never a quiet pass —
  # the script's own WARNING lines (offline classification; and, when the
  # machine-level cache is cold, the missing binary and the URL it would have
  # fetched) are repeated here so the gate output carries the reason itself.
  echo "  vuln-scan  !! SKIPPED — offline (fail-soft by design; NOT a clean result; log: $LOGDIR/vuln-scan.log)"
  grep -F 'WARNING' "$LOGDIR/vuln-scan.log" | sed 's/^/             /' || true
else
  fails=$((fails + 1))
  echo "  vuln-scan  EXIT=$scan  (known vulnerabilities or scan error — log: $LOGDIR/vuln-scan.log)"
fi

# ---- docs audit (the served manual exported first — 242a) --------------------
# scripts/docs-audit.sh checks docs/ AND build/skill-docs/, which
# `:modules:mcp-server:docsExport` renders from the tree under gate. Both
# steps write their own log; the export's failure is its own verdict line.
echo
run_stage dexp 0 "$LOGDIR/docs-export.log" :modules:mcp-server:docsExport -q
if [ "$dexp" -ne 0 ]; then
  fails=$((fails + 1))
  echo "  docs-audit  EXIT=$dexp  (docsExport failed — log: $LOGDIR/docs-export.log)"
else
  daudit=0
  verification::run_stage ./scripts/docs-audit.sh > "$LOGDIR/docs-audit.log" 2>&1 || daudit=$?
  verification::require_stage_owner "$daudit" "$LOGDIR/docs-audit.log"
  if [ "$daudit" -eq 0 ]; then
    echo "  docs-audit  PASS — $(tail -n 1 "$LOGDIR/docs-audit.log")"
  else
    fails=$((fails + 1))
    echo "  docs-audit  EXIT=$daudit  (log: $LOGDIR/docs-audit.log)"
    grep -vE '^\s*$' "$LOGDIR/docs-audit.log" | tail -n 5 | sed 's/^/             /' || true
  fi
fi

echo "--------------------------------------------------------------"
# Skipped stages are surfaced in the summary (014/F4): a PASS that
# silently dropped a guard is the failure mode this round fixed.
if [ "$skips" -gt 0 ]; then
  skip_note=", $skips stage(s) skipped (named above)"
else
  skip_note=""
fi
if [ "$fails" -eq 0 ]; then
  echo "  GATE A PASS — $CYCLES cycle(s), $((CYCLES * 3)) invocations, 0 failures${skip_note}"
  if [ "$WITH_WORKSTATION_BROWSER" -eq 0 ]; then
    exit 0
  fi

  # Workstation browser tail (invoked only via dp-test gate --with-workstation-browser):
  # runs under the SAME held gate lock across Gate A and Browser,
  # keeping browser argv independent of GATE_GRADLE_ARGS.
  echo
  BROWSER_RESULTS="$ROOT/tests/browser-tests/build/test-results/test"
  BROWSER_MARKER="$LOGDIR/browser.marker"
  BROWSER_LOG="$LOGDIR/browser.log"
  if ! rm -rf "$BROWSER_RESULTS" || [ -e "$BROWSER_RESULTS" ] || ! touch "$BROWSER_MARKER"; then
    echo "WORKSTATION GATE FAIL — could not clear prior browser results under $BROWSER_RESULTS"
    exit 1
  fi
  browser_avail="$(verification::_mem_avail_mb)"
  browser_floor="$(verification::_mem_floor_mb)"
  if [ "${browser_floor:-0}" -gt 0 ]; then
    if [ -z "${browser_avail:-}" ]; then
      echo "WORKSTATION GATE FAIL — cannot read memory availability before browser phase"
      exit 2
    fi
    if [ "$browser_avail" -lt "$browser_floor" ]; then
      echo "WORKSTATION GATE FAIL — available memory ${browser_avail} MB below floor ${browser_floor} MB before browser phase"
      exit 75
    fi
  fi
  browser_args=(--no-daemon -Pkotlin.compiler.execution.strategy=in-process -Dorg.gradle.jvmargs=-Xmx5g --no-build-cache -Pdp.browser.ciPatience=true)
  if [[ "${browser_avail:-0}" =~ ^[0-9]+$ ]] && [ "$browser_avail" -ge $((112 * 1024)) ]; then
    browser_args+=(--max-workers=16 -Pdp.test.forks.e2e=12)
  fi
  echo "Running the full browser suite on $(git rev-parse --short HEAD). Log: $BROWSER_LOG"
  : > "$BROWSER_LOG.started"
  brc=0
  verification::run_stage ./gradlew "${browser_args[@]}" :tests:browser-tests:test --rerun :tests:browser-tests:verifyTestsExecuted > "$BROWSER_LOG" 2>&1 || brc=$?
  verification::require_stage_owner "$brc" "$BROWSER_LOG"
  if [ "$brc" -ne 0 ]; then
    echo "WORKSTATION GATE FAIL — browser verification exited $brc; see $BROWSER_LOG"
    exit "$brc"
  fi
  fresh_rc=0
  stale_browser="$(python3 - "$BROWSER_RESULTS" "$BROWSER_MARKER" <<'BRPY'
import glob, os, sys
res_dir, marker = sys.argv[1], sys.argv[2]
m = os.path.getmtime(marker)
xmls = sorted(glob.glob(os.path.join(res_dir, "TEST-*.xml")))
if not xmls:
    print("no browser XML files produced")
else:
    stale = [os.path.basename(p) for p in xmls if os.path.getmtime(p) < m]
    if stale:
        print("stale browser XML: " + ", ".join(stale[:5]))
BRPY
)" || fresh_rc=$?
  if [ "$fresh_rc" -ne 0 ] || [ -n "$stale_browser" ]; then
    echo "WORKSTATION GATE FAIL — browser results not fresh (rc=$fresh_rc): ${stale_browser:-freshness check failed}"
    exit 1
  fi
  if ! recount="$(./scripts/test-recount.sh tests/browser-tests/build/test-results/test)" ||
     [[ ! "$recount" =~ ^files=[1-9][0-9]*" tests="[1-9][0-9]*" failures=0 errors=0 skipped=0 unreadable=0"$ ]]; then
    echo "WORKSTATION GATE FAIL — incomplete, skipped, or failing browser results: ${recount:-<recount failed>}"
    exit 1
  fi
  echo "Browser suite: $recount"
  # The workstation launcher reports PASS after the service has stopped.
  if declare -F workstation_gate_pass >/dev/null; then
    workstation_gate_pass || exit 1
  else
    echo "WORKSTATION GATE PASS — Gate A and the full browser suite passed"
  fi
  exit 0
fi
echo "  GATE A FAIL — $fails failed invocation(s), of which $crashes were tooling crashes${skip_note}"
[ "$crashes" -gt 0 ] && echo "  A tooling crash is NOT a red test suite. Re-run before drawing any conclusion,"
[ "$crashes" -gt 0 ] && echo "  and confirm no other build actor was touching this tree."
[ "$WITH_WORKSTATION_BROWSER" -eq 0 ] || echo "WORKSTATION GATE FAIL — Gate A exited 1"
exit 1
