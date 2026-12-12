#!/usr/bin/env bash
# #472: execute the real wrappers against isolated fixtures. Never call Gradle.
set -eu
ROOT="$(cd "$(dirname "$0")/.." && pwd)"
source "$ROOT/scripts/pregate-2b-lib.sh"
source "$ROOT/scripts/pregate-results-lib.sh"
T="$(mktemp -d /tmp/pregate-safety.XXXXXX)"
trap 'rm -rf "$T"' EXIT
# #983: every copied wrapper's temp base is a fixture directory, never the real /tmp.
mkdir -p "$T/fixture-tmp"; export TMPDIR="$T/fixture-tmp"

fail() { echo "  FAIL $*" >&2; exit 1; }
ok() { echo "  ok   $*"; }

F="$T/fixture"
pgres::_fixture "$F"
mkdir -p "$F/tests/browser-tests/src/test/kotlin/co/x"
src="$F/tests/browser-tests/src/test/kotlin/co/x"
build="$F/tests/browser-tests/build.gradle.kts"
printf '// fixture\n' > "$build"
printf 'package co.x\nabstract class BrowserSuite\n' > "$src/BrowserSuite.kt"
for n in 1 2 3 4 5 6; do
  cat > "$src/Case${n}Test.kt" <<EOF
package co.x
class Case${n}Test : BrowserSuite() {
    @org.junit.jupiter.api.Test
    fun run() {}
}
EOF
done

plan="$(pg2b::plan_module browser-tests "$build" "$src" "$src/BrowserSuite.kt")"
[ "$plan" = deferred ] || fail "shared base expanded past five classes: $plan"
ok 'large shared-base selection deferred'
plan="$(pg2b::plan_module browser-tests "$build" "$src" "$src/Case1Test.kt")"
[ "$plan" = $'focused\nco.x.Case1Test' ] || fail 'changed concrete class not focused'
ok 'one concrete class stays focused'
plan="$(pg2b::plan_module browser-tests "$build" "$src" "$src/Case"{1,2,3,4,5}Test.kt)"
[ "$(printf '%s\n' "$plan" | wc -l)" -eq 6 ] || fail 'five-class boundary'
ok 'five-class boundary remains focused'

# The argv boundary must independently refuse accidental caller regressions.
for plan in whole 'focused' 'focused *' 'focused co.x.A co.x.B co.x.C co.x.D co.x.E co.x.F'; do
  words=(); read -r -a words <<< "$plan"
  if args="$(pg2b::gradle_args browser-tests "${words[@]}" 2>/dev/null)"; then
    fail "unsafe argv accepted: $plan"
  fi
  [ -z "$args" ] || fail "unsafe plan emitted partial argv: $plan"
done
[ -z "$(pg2b::gradle_args browser-tests deferred)" ] || fail 'deferred emitted argv'
ok 'unfiltered, empty, wildcard and oversized argv refused'

# The fixture has a changed browser build file and >5 changed classes. The
# real pregate must defer them, preserve that fact, and still run focused E2E.
pgres::_run_fixture "$F" || fail 'bounded pregate fixture'
! grep -q ':tests:browser-tests:test' "$F/pregate-argv.log" || fail 'browser task launched'
grep -q 'co.x.ChangedE2eTest' "$F/pregate-argv.log" || fail 'focused E2E missing'
grep -q 'deferred=tests/browser-tests' "$F/.pregate-logs/0-verdict.log" || fail 'deferred verdict missing'
grep -q 'status=deferred' "$F"/.pregate-logs/runs/*/MANIFEST.txt || fail 'deferred manifest missing'
while IFS= read -r args; do
  [[ "$args" == *'--no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1'* ]] || fail 'unbounded Gradle invocation'
  [[ " $args " == *' --build-cache '* ]] || fail "pregate invocation without --build-cache (#480): $args"
  [[ " $args " == *' -Pdp.test.heap=2g '* ]] || fail "pregate invocation without -Pdp.test.heap=2g (#1058): $args"
done < "$F/pregate-argv.log"
[ "$(wc -l < "$F/pregate-argv.log")" -ge 4 ] || fail 'too few recorded Gradle invocations to check'
ok 'real pregate defers browser coverage and limits every Gradle invocation'
ok 'every pregate Gradle invocation passes --build-cache (#480)'
ok 'every pregate Gradle invocation passes -Pdp.test.heap=2g (#1058)'

# Resource selection changes only the common Gradle argv; the launcher must forward
# the base and mode exactly, and must leave slot ownership to the checkout.
(
  source "$ROOT/scripts/pregate-plan-lib.sh"
  pgplan::resource_args serial 250000
  [[ " ${PG_COMMON[*]} " == *' --no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1 '* ]] || exit 1
  for available in 114687 unreadable; do
    pgplan::resource_args workstation "$available"
    [[ " ${PG_COMMON[*]} " == *' --no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1 '* ]] || exit 1
  done
  pgplan::resource_args workstation 114688
  [[ " ${PG_COMMON[*]} " == *' --parallel --max-workers=12 -Pdp.test.forks=6 -Pdp.test.forks.e2e=2 '* ]] || exit 1
  [[ " ${PG_COMMON[*]} " == *' -Pdp.test.heap=2g -PversionLifecycle.sequences=200 --build-cache '* ]] || exit 1
  [[ " ${PG_COMMON[*]} " == *' -Pdp.test.js.forks=4 '* ]] || exit 1
  if pgplan::resource_args typo 250000 2>/dev/null; then exit 1; fi
) || fail 'resource profile boundaries'
cat > "$T/test runner" <<'RUNNER'
#!/usr/bin/env bash
[[ $# == 3 && $1 == pregate && $2 == --plan && $3 == HEAD ]] || exit 1
shift
export DATAPIPELINES_PREGATE_PROFILE=workstation
exec ./scripts/pregate.sh "$@"
RUNNER
chmod +x "$T/test runner"
git -C "$F" config --local datapipelines.pregateRunner "$T/test runner"
(cd "$F" && ./scripts/pregate.sh --plan HEAD) > "$T/launcher-plan" || fail 'checkout launcher'
grep -Fq -- '--no-daemon -Pkotlin.compiler.execution.strategy=in-process' "$T/launcher-plan" || fail 'profile not applied'
git -C "$F" config --local --unset datapipelines.pregateRunner
ok 'workstation launcher preserves arguments, low-memory limit and validation settings'

# The combined build owns both Gradle task sets, with separate retained XML even if
# either side fails. Pin the fixture's memory probe independently of the test host.
for mode in happy fail-2 fail-2b joined-no-status joined-no-xml; do
  J="$T/joined-$mode"
  pgres::_fixture "$J" "$mode"
  echo 'pgplan::available_mib() { echo 114688; }' >> "$J/scripts/pregate-plan-lib.sh"
  rc=0; DATAPIPELINES_PREGATE_PROFILE=workstation pgres::_run_fixture "$J" || rc=$?
  expected=0; [[ $mode == happy ]] || expected=1
  [[ $rc == "$expected" ]] || fail "joined $mode: wrong verdict $rc"
  run=("$J"/.pregate-logs/runs/*)
  [[ $(grep -cF 'co.x.ChangedE2eTest' "$J/pregate-argv.log") == 1 ]] || fail "joined $mode: focused suite ran twice or was lost"
  grep -F 'co.x.ChangedE2eTest' "$J/pregate-argv.log" | grep -Fq ':modules:auth:check' || fail "joined $mode: separate Gradle invocations"
  [[ -f "${run[0]}/2/modules/auth/build/test-results/test/TEST-co.x.StageTwoTest.xml" ]] || fail "joined $mode: no module XML"
  [[ $mode == joined-no-xml || -f "${run[0]}/2b/tests/integration-tests/build/test-results/test/TEST-co.x.ChangedE2eTest.xml" ]] || fail "joined $mode: no focused XML"
  grep -q '^shared-gradle stages=2,2b exit=' "${run[0]}/MANIFEST.txt" || fail "joined $mode: no shared outcome"
done
ok 'focused suites share one module build, keep separate reports, and either failure blocks the lane'

# #596: console and retained manifest must name the module's actual full-run home.
for module in browser-tests integration-tests; do
  case "$module" in
    browser-tests) destination='CI on next'; reason=CI-next-required ;;
    integration-tests) destination='Gate A and CI'; reason=Gate-A-and-CI-required ;;
  esac
  D="$T/deferral-$module"
  pgres::_fixture "$D"
  mkdir -p "$D/tests/$module"
  printf '// changed build\n' >> "$D/tests/$module/build.gradle.kts"
  plan="$(pg2b::plan_module "$module" "$D/tests/$module/build.gradle.kts" \
    "$D/tests/$module/src/test/kotlin" "$D/tests/$module/build.gradle.kts" 2> "$T/deferral.out")"
  [ "$plan" = deferred ] || fail "$module build change was not deferred"
  grep -qF "deferred to $destination)" "$T/deferral.out" || fail "$module deferral destination: $(cat "$T/deferral.out")"
  pgres::_run_fixture "$D" || fail "$module deferral fixture"
  grep -q "stage=2b-$module status=deferred .*${reason}" "$D"/.pregate-logs/runs/*/MANIFEST.txt || fail "$module manifest destination"
done
ok 'browser deferrals name CI on next; integration deferrals name Gate A and CI (console and manifest)'

# #576: exercise the real git-diff planner, including a committed layout-only diff.
L="$T/layout fixture"
pgres::_fixture "$L"
layout='modules/web/src/main/resources/templates/layouts/default.html'
mkdir -p "$L/$(dirname "$layout")"
printf '<html>base</html>\n' > "$L/$layout"
(cd "$L" && git add -A && git commit -qm 'layout fixture base' && git branch -f main HEAD)
printf '<html>changed shell</html>\n' >> "$L/$layout"
(cd "$L" && git add "$layout" && git commit -qm 'layout-only change')
(cd "$L" && bash scripts/pregate.sh --plan HEAD^) > "$T/layout-plan"
cat "$T/layout-plan"
expected=$'focused\nco.datapipelines.integration.JarSmokeE2eTest\nco.datapipelines.integration.LocalLoginE2eTest\nco.datapipelines.integration.WriteSurfaceStampingE2eTest'
actual="$(sed -n '/^selection tests\/integration-tests:$/,/^deferred=/p' "$T/layout-plan" | sed '1d;$d')"
[ "$actual" = "$expected" ] || fail "layout-only selection: expected [$expected], got [$actual]"
! grep -q '^selection tests/browser-tests:' "$T/layout-plan" || fail 'layout selected browser tests'
ok 'committed layout-only diff selects exactly the three shell-render integration classes'

# A diff path with spaces still selects the fixed names, and repeated layouts or
# a changed allowlisted class must not consume the budget twice.
printf '<html>second shell</html>\n' > "$L/$(dirname "$layout")/another shell.html"
isrc="$L/tests/integration-tests/src/test/kotlin/co/x"
printf 'package co.datapipelines.integration\nclass JarSmokeE2eTest {\n    @org.junit.jupiter.api.Test\n    fun run() {}\n}\n' > "$isrc/ShellWitness.kt"
(cd "$L" && bash scripts/pregate.sh --plan HEAD^) > "$T/layout-deduplicated"
actual="$(sed -n '/^selection tests\/integration-tests:$/,/^deferred=/p' "$T/layout-deduplicated" | sed '1d;$d')"
[ "$actual" = "$expected" ] || fail 'layout and changed-test union was not deduplicated'
ok 'layout diff path with spaces and changed allowlisted class preserve the exact three-class selection'

# Union and deduplicate ordinary changed classes before applying the same budget.
for n in 1 2 3; do
  printf 'package co.x\nclass Extra%sTest {\n    @org.junit.jupiter.api.Test\n    fun run() {}\n}\n' "$n" > "$isrc/Extra${n}Test.kt"
  (cd "$L" && bash scripts/pregate.sh --plan HEAD^) > "$T/layout-budget-$n"
  if [ "$n" -le 2 ]; then
    grep -q '^focused$' "$T/layout-budget-$n" || fail "layout union with $n classes not focused"
    grep -q "^co.x.Extra${n}Test$" "$T/layout-budget-$n" || fail 'changed class missing from layout union'
  else
    grep -q '^deferred=tests/integration-tests$' "$T/layout-budget-$n" || fail 'six-class layout union not deferred'
    grep '^stage=2b ' "$T/layout-budget-$n" | grep -q 'command=(none)' || fail 'deferred layout union emitted argv'
  fi
done
cat "$T/layout-budget-3"
ok 'layout classes union with changed tests; five stay focused and six defer without truncation'

# #480: the cache is the pregate's alone. gate.sh's clean build and CI must compile from cold,
# so neither may pass the flag, and no project file may turn caching on for every build.
for cold in "$ROOT/scripts/gate.sh" "$ROOT"/.github/workflows/*.yml; do
  [ -f "$cold" ] || fail "cold-build file missing: $cold"
  [ "$(grep -cF -e '--build-cache' "$cold" || true)" -eq 0 ] || fail "--build-cache in a cold build: $cold"
done
for global in "$ROOT/gradle.properties" "$ROOT/scripts/gate.sh" "$ROOT"/.github/workflows/*.yml; do
  [ "$(grep -cF 'org.gradle.caching' "$global" || true)" -eq 0 ] || fail "org.gradle.caching set globally: $global"
done
ok 'gate.sh, CI workflows and gradle.properties never enable the build cache (#480)'

# #485: two pregate-class slots across checkouts, the gate exclusive, one holder per
# checkout, older copies respected, a memory floor. Every holder lives in a subshell;
# every contender closes the inherited descriptors, exactly like an independent session.
G="$T/other-checkout"
mkdir -p "$G/scripts/lib" "$G/.gate-logs"
cp "$ROOT/scripts/gate.sh" "$G/scripts/"
cp "$ROOT/scripts/lib/verification-lock.sh" "$ROOT/scripts/lib/temp-hygiene.sh" "$ROOT/scripts/lib/temp-hygiene-helper.py" "$G/scripts/lib/"
printf 'prior gate evidence\n' > "$G/.gate-logs/sentinel"
export XDG_CACHE_HOME="$F/.fixture-cache"
CACHE="$XDG_CACHE_HOME/datapipelines"
source "$ROOT/scripts/lib/verification-lock.sh"
# The pre-#485 library verbatim: what a lane copy made before this change runs.
cat > "$T/old-verification-lock.sh" <<'OLDLOCK'
# shellcheck shell=bash
# One gate/pregate per user across worktrees. Acquire BEFORE deleting logs or
# starting Gradle. Keep fd 9 in the wrapper, close it in Gradle children so an
# idle daemon cannot retain the lock after the wrapper exits. Never unlink it:
# replacing a locked inode would let a second wrapper acquire a different lock.
verification::lock() {
  local kind="$1" root="$2"
  local dir="${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines"
  command -v flock >/dev/null 2>&1 || {
    echo "verification refused: flock is required (install util-linux)." >&2
    return 2
  }
  mkdir -p "$dir" || return 2
  exec 9>>"$dir/verification.lock" || return 2
  if ! flock -n 9; then
    echo "verification busy: another gate/pregate holds $dir/verification.lock" >&2
    if [ -r "$dir/verification-holder.txt" ]; then
      cat "$dir/verification-holder.txt" >&2
    fi
    exec 9>&-
    return 75
  fi
  printf 'kind=%s pid=%s cwd=%s started=%s\n' "$kind" "$$" "$root" \
    "$(date -u '+%Y-%m-%dT%H:%M:%SZ')" > "$dir/verification-holder.txt" || {
      exec 9>&-
      return 2
    }
}
OLDLOCK
contend() { # script → rc, combined output in $T/refused; a gate fixture is only ever refused
  local args=()
  [[ "$1" != */pregate.sh ]] || args=(HEAD)
  rc=0
  bash "$1" "${args[@]}" 9>&- 10>&- 11>&- > "$T/refused" 2>&1 || rc=$?
}
argv_count() { wc -l < "$F/pregate-argv.log"; }
evidence_state() { (cd "$F" && find .pregate-logs pregate-argv.log -type f -exec cksum {} + | sort); }
refused_pregate() { # case → the pregate contender refused before any work
  local before; before="$(evidence_state)"
  contend "$F/scripts/pregate.sh"
  [ "$rc" -eq 75 ] || fail "$1: pregate not refused ($rc)"
  [ "$before" = "$(evidence_state)" ] || fail "$1: refused pregate touched evidence or launched Gradle"
}
refused_gate() { # case → the gate contender refused before erasing evidence
  contend "$G/scripts/gate.sh"
  [ "$rc" -eq 75 ] || fail "$1: gate not refused ($rc)"
  [ "$(cat "$G/.gate-logs/sentinel")" = 'prior gate evidence' ] || fail "$1: refused gate erased evidence"
}

# (1) one pregate-class holder elsewhere: a pregate in another checkout RUNS on slot 1.
(
  verification::lock fixture "$T" || fail 'case 1: holder'
  before="$(argv_count)"
  contend "$F/scripts/pregate.sh"
  [ "$rc" -eq 0 ] || fail "case 1: second pregate refused ($rc): $(grep -m2 '^verification' "$T/refused")"
  [ "$(argv_count)" -gt "$before" ] || fail 'case 1: second pregate launched no Gradle'
  grep -q "^kind=fixture pid=.* cwd=$T " "$CACHE/verification-holder.0.txt" || fail 'case 1: holder record'
  grep -q "^kind=pregate pid=.* cwd=$F " "$CACHE/verification-holder.1.txt" || fail 'case 1: second holder record'
)
ok 'case 1: two pregate-class holders coexist in different checkouts'

# A web check that runs the fixed-port relay suite refuses to overlap an older lane.
relay_fixture="$F/modules/web/src/test/js/dashboard-relay-check.test.mjs"
mkdir -p "$(dirname "$relay_fixture")"
touch "$relay_fixture"
(
  verification::lock fixture "$T/old-lane" || fail 'relay: holder'
  refused_pregate 'relay suite'
  grep -q 'pregate-relay needs every verification slot' "$T/refused" || fail 'relay suite did not claim both slots'
  bash "$F/scripts/pregate.sh" --lint-only HEAD 9>&- 10>&- 11>&- > "$T/refused" 2>&1 || fail 'lint unnecessarily needs both slots'
)
(
  verification::lock pregate-relay "$T/web-lane" || fail 'relay: exclusive holder'
  refused_pregate 'relay suite holds both slots'
)
rm "$relay_fixture"
ok 'fixed-port relay checks exclude other lanes in both directions; lint can share'

# (2) both slots held: a third pregate-class contender is refused naming both.
(
  verification::lock fixture-a "$T/a" || fail 'case 2: holder a'
  (
    verification::lock fixture-b "$T/b" || fail 'case 2: holder b'
    refused_pregate 'case 2'
    grep -q "slot=0 kind=fixture-a .*cwd=$T/a " "$T/refused" || fail 'case 2: holder a not named'
    grep -q "slot=1 kind=fixture-b .*cwd=$T/b " "$T/refused" || fail 'case 2: holder b not named'
  )
)
ok 'case 2: a third pregate-class contender is refused with both holders named'

# (3) one pregate-class holder: a gate contender is refused and erases nothing.
(
  verification::lock fixture "$T" || fail 'case 3: holder'
  refused_gate 'case 3'
  grep -q "slot=0 kind=fixture .*cwd=$T " "$T/refused" || fail 'case 3: holder not named'
  ! verification::_held "$CACHE/verification.slot.1" || fail 'case 3: refused gate kept slot 1'
  ! verification::_held "$CACHE/verification.lock" || fail 'case 3: refused gate kept the old lock'
)
ok 'case 3: a gate is refused while a pregate-class holder lives, releasing what it took'

# (3b) only slot 1 held: the gate takes slot 0 first, then must give it back.
(
  exec 9>>"$CACHE/verification.slot.1"; flock -n 9 || fail 'case 3b: slot-1 holder'
  printf 'kind=fixture-1 pid=%s cwd=%s started=x\n' "$$" "$T/one" > "$CACHE/verification-holder.1.txt"
  refused_gate 'case 3b'
  grep -q "slot=1 kind=fixture-1 .*cwd=$T/one " "$T/refused" || fail 'case 3b: slot-1 holder not named'
  ! verification::_held "$CACHE/verification.slot.0" || fail 'case 3b: refused gate kept slot 0'
  ! verification::_held "$CACHE/verification.lock" || fail 'case 3b: refused gate kept the old lock'
  # A caller that continues after 75 (the process exit above releases anyway).
  (
    exec 9>&- 10>&- 11>&-
    rc=0; verification::lock gate "$T/in-process" 2> "$T/refused" || rc=$?
    [ "$rc" -eq 75 ] || fail "case 3b: in-process gate not refused ($rc)"
    ! verification::_held "$CACHE/verification.slot.0" || fail 'case 3b: in-process refused gate kept slot 0'
    ! verification::_held "$CACHE/verification.lock" || fail 'case 3b: in-process refused gate kept the old lock'
  )
)
ok 'case 3b: a gate that gets one slot and not the other releases what it took'

# (4) a gate holder: both contenders are refused, nothing erased, nothing launched.
(
  verification::lock gate "$T" || fail 'case 4: gate holder'
  refused_pregate 'case 4'
  grep -q "kind=gate .*cwd=$T " "$T/refused" || fail 'case 4: gate not named to pregate'
  refused_gate 'case 4'
  grep -q "kind=gate .*cwd=$T " "$T/refused" || fail 'case 4: gate not named to gate'
)
ok 'case 4: a gate holder refuses pregate and gate before either touches evidence'

# (5) a live holder in THIS checkout: refused for the checkout even with slot 1 free.
(
  verification::lock fixture "$F" || fail 'case 5: holder'
  refused_pregate 'case 5'
  grep -q 'this checkout already has a live holder' "$T/refused" || fail 'case 5: same-checkout reason missing'
  grep -q "slot=0 kind=fixture .*cwd=$F " "$T/refused" || fail 'case 5: holder not named'
  ! verification::_held "$CACHE/verification.slot.1" || fail 'case 5: slot 1 was not free'
)
ok 'case 5: a second holder for one checkout is refused with a slot free'

# (6) an older copy holding verification.lock: both new contenders are refused.
(
  exec 9>>"$CACHE/verification.lock"; flock -n 9 || fail 'case 6: legacy holder'
  printf 'kind=legacy pid=%s cwd=%s started=x\n' "$$" "$T/legacy" > "$CACHE/verification-holder.txt"
  refused_pregate 'case 6'
  grep -q "kind=legacy .*cwd=$T/legacy " "$T/refused" || fail 'case 6: legacy holder not named to pregate'
  refused_gate 'case 6'
  grep -q "kind=legacy .*cwd=$T/legacy " "$T/refused" || fail 'case 6: legacy holder not named to gate'
)
ok 'case 6: an older copy holding the pre-#485 lock refuses new pregate and gate'

# (6b) a new gate holds the pre-#485 lock too: an older copy is refused, naming the gate.
(
  verification::lock gate "$T" || fail 'case 6b: gate holder'
  rc=0
  bash -c 'source "$1"; verification::lock old-copy "$2"' _ "$T/old-verification-lock.sh" "$T/old" \
    9>&- 10>&- 11>&- > "$T/refused" 2>&1 || rc=$?
  [ "$rc" -eq 75 ] || fail "case 6b: older copy not refused by a gate ($rc)"
  grep -q "kind=gate .*cwd=$T " "$T/refused" || fail 'case 6b: gate not named to the older copy'
)
ok 'case 6b: a gate refuses an older pregate copy'

# (7) the kernel released every slot and the old lock: a gate takes them all after exit.
(verification::lock gate "$T") || fail 'case 7: slots or lock not released after exit'
pgres::_run_fixture "$F" || fail 'case 7: pregate could not run after holders exited'
ok 'case 7: every slot and the old lock are released on exit'

# (8) the lint lock is per checkout: a lint conflicts only with work in its own checkout.
slots_free() { # a contender's children may hold its slot for a moment after it exits
  local i
  for i in $(seq 1 200); do
    verification::_held "$CACHE/verification.slot.0" || verification::_held "$CACHE/verification.slot.1" || return 0
    sleep 0.05
  done
  return 1
}
lint_in() { # checkout → rc, combined output in $T/refused
  rc=0
  bash "$1/scripts/pregate.sh" --lint-only HEAD 9>&- 10>&- 11>&- > "$T/refused" 2>&1 || rc=$?
}
(
  verification::lock gate "$T" || fail 'case 8a: gate holder'
  before="$(argv_count)"; lint_in "$F"
  [ "$rc" -eq 0 ] || fail "case 8a: lint refused beside a gate elsewhere ($rc): $(grep -m2 '^verification' "$T/refused")"
  [ "$(argv_count)" -gt "$before" ] || fail 'case 8a: lint launched no Gradle'
)
(
  verification::lock lint "$T/other" || fail 'case 8b: lint holder elsewhere'
  lint_in "$F"
  [ "$rc" -eq 0 ] || fail "case 8b: a lint elsewhere refused this checkout's lint ($rc)"
  contend "$F/scripts/pregate.sh"
  [ "$rc" -eq 0 ] || fail "case 8b: a lint elsewhere refused this checkout's pregate ($rc)"
)
(
  verification::lock lint "$F" || fail 'case 8c: lint holder here'
  ! verification::_held "$CACHE/verification.slot.0" && ! verification::_held "$CACHE/verification.lock" ||
    fail 'case 8c: a lint took a slot or the old lock'
  lint_in "$F"
  [ "$rc" -eq 75 ] && grep -q 'a lint is already running in this checkout' "$T/refused" || fail "case 8c: second lint here not refused ($rc)"
  refused_pregate 'case 8c'
  grep -q 'a lint in this checkout' "$T/refused" || fail 'case 8c: pregate refusal did not name the lint'
  slots_free || fail 'case 8c: the slots stayed held after the contenders exited'
  (
    exec 9>&- 10>&- 11>&-
    # A subshell: the gate's exec would make a 2> on this call this shell's stderr from then on.
    rc=0; (verification::lock gate "$F") 2> "$T/refused" || rc=$?
    [ "$rc" -eq 75 ] && grep -q 'a lint is running in this checkout' "$T/refused" ||
      fail "case 8c: gate here not refused ($rc): $(head -c 300 "$T/refused")"
    ! verification::_held "$CACHE/verification.slot.0" && ! verification::_held "$CACHE/verification.lock" ||
      fail 'case 8c: refused gate kept a slot or the old lock'
  )
)
(
  verification::lock fixture "$F" || fail 'case 8d: pregate-class holder here'
  lint_in "$F"
  [ "$rc" -eq 75 ] && grep -q "slot=0 kind=fixture .*cwd=$F " "$T/refused" || fail "case 8d: lint beside this checkout's holder not refused ($rc)"
)
eval "$(sed -n '/^PREGATE_LINT_WORKERS=/,/^}/p' "$ROOT/scripts/pregate.sh")"
wide=(--parallel --max-workers=12 -Pdp.test.forks=6); narrow=(--no-parallel --max-workers=1)
pregate_lint_width wide; pregate_lint_width narrow
[ "${wide[*]}" = "--parallel --max-workers=$PREGATE_LINT_WORKERS -Pdp.test.forks=6" ] || fail "case 8e: lint width not capped: ${wide[*]}"
[ "${narrow[*]}" = '--no-parallel --max-workers=1' ] || fail "case 8e: lint width raised a serial run: ${narrow[*]}"
ok 'case 8: lint takes its own checkout only, beside gates, pregates and lints elsewhere, capped in width'

# (9)/(10) the memory floor refuses before any record or evidence; 0 admits.
FC="$T/floor-cache"
memtotal="$(awk '/^MemTotal:/ { print int($2 / 1024) + 1; exit }' /proc/meminfo)"
before="$(evidence_state)"
rc=0
DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB="$memtotal" XDG_CACHE_HOME="$FC" \
  bash "$F/scripts/pregate.sh" HEAD 9>&- > "$T/refused" 2>&1 || rc=$?
[ "$rc" -eq 75 ] || fail "case 9: pregate under the floor not refused ($rc)"
grep -q "^verification refused: MemAvailable [0-9]* MB below floor $memtotal MB" "$T/refused" || fail 'case 9: floor message'
[ "$before" = "$(evidence_state)" ] || fail 'case 9: refused pregate touched evidence or launched Gradle'
[ ! -e "$FC" ] || fail 'case 9: refused pregate created the cache or a holder record'
rc=0
(DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB="$memtotal" XDG_CACHE_HOME="$FC" verification::lock gate "$T") 2> "$T/refused" || rc=$?
[ "$rc" -eq 75 ] && [ ! -e "$FC" ] || fail "case 9: gate under the floor not refused ($rc)"
before="$(argv_count)"; rc=0
DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB=0 XDG_CACHE_HOME="$FC" \
  bash "$F/scripts/pregate.sh" HEAD 9>&- > "$T/refused" 2>&1 || rc=$?
[ "$rc" -eq 0 ] && [ "$(argv_count)" -gt "$before" ] || fail "case 10: floor 0 did not admit ($rc)"
garbage="$(DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB=12x verification::_mem_floor_mb 2> "$T/garbage")"
[ "$garbage" = "$VERIFICATION_MEM_FLOOR_DEFAULT_MB" ] && grep -q "'12x' is not an integer" "$T/garbage" || fail 'garbage floor'
[ "$(DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB= verification::_mem_floor_mb 2>&1)" = "$VERIFICATION_MEM_FLOOR_DEFAULT_MB" ] || fail 'empty floor'
ok 'cases 9-10: the floor refuses gate and pregate before any record; 0 admits; garbage reads the default'
# #1095: keep the recorded resident-memory estimate tied to the actual test heap.
[ "$(grep -c '^[[:space:]]*PG_COMMON=(' "$ROOT/scripts/pregate-plan-lib.sh")" -eq 1 ] || fail 'floor: expected exactly one PG_COMMON=( line (#1095)'
pregate_heap="$(sed -n '/^[[:space:]]*PG_COMMON=(/s/.* -Pdp.test.heap=\([^ )]*\).*/\1/p' "$ROOT/scripts/pregate-plan-lib.sh")"
[ "$pregate_heap" = "$VERIFICATION_PREGATE_TEST_HEAP" ] || fail "floor: measured test heap $VERIFICATION_PREGATE_TEST_HEAP differs from pregate heap $pregate_heap; measure the test JVM again (#1095)"
[ "${#VERIFICATION_PREGATE_PEAK_MB[@]}" -eq 3 ] || fail 'floor: expected three recorded JVM peaks (#1095)'
peak_sum=0
for peak in "${VERIFICATION_PREGATE_PEAK_MB[@]}"; do
  [[ "$peak" =~ ^[0-9]+$ ]] && [ "$((10#$peak))" -gt 0 ] || fail "floor: peak must be a positive integer: $peak (#1095)"
  peak_sum=$((peak_sum + 10#$peak))
done
[ "$((VERIFICATION_MEM_FLOOR_DEFAULT_MB % 1024))" -eq 0 ] &&
  [ "$VERIFICATION_MEM_FLOOR_DEFAULT_MB" -ge "$peak_sum" ] &&
  [ "$((VERIFICATION_MEM_FLOOR_DEFAULT_MB - peak_sum))" -lt 1024 ] || fail "floor: default $VERIFICATION_MEM_FLOOR_DEFAULT_MB MB is not sum $peak_sum MB rounded up to the GB (#1095)"
[ "$(grep -c "default ${VERIFICATION_MEM_FLOOR_DEFAULT_MB} MB" "$ROOT/DEVELOPMENT.md")" -eq 1 ] || fail "floor: DEVELOPMENT.md must state default $VERIFICATION_MEM_FLOOR_DEFAULT_MB MB exactly once (#1095)"
ok "the floor is the estimate from the recorded JVM peaks at the pregate's test heap, and DEVELOPMENT.md states it (#1095)"
echo '  resource safety self-test: PASS'

# #479: the production wrappers, planner and evidence reducer, with no real tools.
run_fixture() { # fixture [flags...]
  local fixture="$1"; shift
  (cd "$fixture" && XDG_CACHE_HOME="$fixture/.fixture-cache" bash scripts/pregate.sh "$@" HEAD > pregate.out 2>&1)
}
run_dir() { local dirs=("$1"/.pregate-logs/runs/*); printf '%s' "${dirs[0]}"; }
P="$T/plan"
pgres::_fixture "$P"
(cd "$P" && XDG_CACHE_HOME="$P/.fixture-cache" bash scripts/pregate.sh --plan HEAD > "$T/preview") || fail 'preview exit'
[ ! -e "$P/.pregate-logs" ] && [ ! -e "$P/pregate-argv.log" ] && [ ! -e "$P/.fixture-cache" ] || fail 'preview mutated logs/cache or ran Gradle'
grep -q 'omission conditional' "$T/preview" || fail 'preview hid conditional guard omission'
run_fixture "$P" || fail 'plan execution'
rd="$(run_dir "$P")"
cmp "$T/preview" "$rd/PLAN.txt" || fail 'preview and execution plans differ'
# The Gradle stages against the Gradle stand-in's record; stage 0 is not Gradle (#797) and
# this fixture changes no dependency file, so its planned command is (none).
grep -qx 'stage=0 command=(none)' "$T/preview" || fail 'unchanged dependencies planned a scan'
sed -n -e '/^stage=0 /d' -e 's/^stage=[^ ]* command=//p' "$T/preview" > "$T/planned"
cmp "$T/planned" "$P/pregate-quoted.log" || fail 'planned and actual commands differ'
ok 'preview is read-only; exact planned and actual argv match'

# #857: the lake-enabled half of the entry inventory must survive a deferred stage 2b.
grep -F 'co.datapipelines.integration.ArchitectureGuardTest' "$P/pregate-argv.log" > "$T/conditional-guards"
grep -qF 'co.datapipelines.integration.LakeEnabledEntryInventoryE2eTest' "$T/conditional-guards" \
  || fail 'lake-enabled entry inventory missing from stage-3 guards'
ok 'stage-3 guards include the lake-enabled entry inventory'

# Invalid refs and arguments refuse before locks, evidence or processes.
I="$T/invalid"; pgres::_fixture "$I"
for arguments in '--help --unknown' '--unknown' '--plan nonexistent-ref-479' 'HEAD HEAD' '--plan --continue-on-failure HEAD' '--self-test HEAD'; do
  rc=0
  (cd "$I" && XDG_CACHE_HOME="$I/.fixture-cache" bash scripts/pregate.sh $arguments > "$T/invalid.out" 2>&1) || rc=$?
  [ "$rc" -eq 2 ] || fail "invalid input exit=$rc: $arguments"
done
[ ! -e "$I/.pregate-logs" ] && [ ! -e "$I/.fixture-cache" ] && [ ! -e "$I/pregate-argv.log" ] || fail 'invalid input mutated state'
ok 'invalid refs, flags and combinations fail before mutation'

# Staged edits belong to both plan and execution, and old bases retain inherited breadth.
(cd "$I" && git add modules/auth/src/main/kotlin/co/x/Auth.kt)
(cd "$I" && bash scripts/pregate.sh --plan HEAD) > "$T/staged" || fail 'staged plan'
grep -q '^modules/auth/src/main/kotlin/co/x/Auth.kt$' "$T/staged" || fail 'staged diff disappeared'
(cd "$I" && git branch main && git commit -qm inherited && git branch -f main HEAD && bash scripts/pregate.sh --plan HEAD^) > "$T/inherited" || fail 'inherited plan'
grep -q 'current-main comparison=different' "$T/inherited" || fail 'inherited base breadth hidden'
ok 'staged edits and inherited breadth remain visible'

# #757/#752: a lane is cut from the local main, which runs ahead of origin/main while a landed
# batch waits for CI on next. A bare run plans the lane's own diff; an explicit origin/main
# still plans the batch (the old default), so one fixture proves both directions.
A="$T/ahead-of-origin"; pgres::_fixture "$A"
mkdir -p "$A/tests/browser-tests/src/test/kotlin/co/x" "$A/docs"
printf '// fixture\n' > "$A/tests/browser-tests/build.gradle.kts"
printf '# guide\n' > "$A/docs/guide.md"
(cd "$A" && git add -A && git commit -qm 'fixture tree' && git branch -M main && git update-ref refs/remotes/origin/main HEAD)
batch='tests/browser-tests/src/test/kotlin/co/x/BatchBrowserTest.kt'
printf 'package co.x\nclass BatchBrowserTest {\n    @org.junit.jupiter.api.Test\n    fun run() {}\n}\n' > "$A/$batch"
(cd "$A" && git add -A && git commit -qm 'landed batch, not on origin yet' && git checkout -qb lane)
printf 'lane edit\n' >> "$A/docs/guide.md"
(cd "$A" && git commit -qam 'lane: docs only')
(cd "$A" && bash scripts/pregate.sh --plan) > "$T/ahead-bare" || fail 'bare plan ahead of origin'
changed="$(sed -n '/^changed files /,/^current-main comparison=/p' "$T/ahead-bare" | sed '1d;$d')"
[ "$changed" = docs/guide.md ] || fail "bare plan is not the lane's own diff: [$(printf '%s' "$changed" | tr '\n' ' ')]"
! grep -q '^selection tests/browser-tests:' "$T/ahead-bare" || fail "bare plan selected the batch's browser class: $batch"
grep -q '^base=main (default:main; origin/main is 1 behind) ' "$T/ahead-bare" || fail "bare base: $(head -1 "$T/ahead-bare")"
(cd "$A" && bash scripts/pregate.sh --plan origin/main) > "$T/ahead-origin" || fail 'explicit origin/main plan'
grep -q '^base=origin/main (explicit) ' "$T/ahead-origin" || fail "explicit base overridden: $(head -1 "$T/ahead-origin")"
grep -qxF "$batch" "$T/ahead-origin" || fail 'explicit origin/main no longer plans the batch file'
sed -n '/^selection tests\/browser-tests:$/,/^deferred=/p' "$T/ahead-origin" | grep -qx 'co.x.BatchBrowserTest' || fail 'explicit origin/main no longer selects the batch class'
(cd "$A" && XDG_CACHE_HOME="$A/.fixture-cache" bash scripts/pregate.sh > pregate.out 2>&1) || fail "bare run: $(tail -3 "$A/pregate.out")"
grep -q '^Pre-gate base=main (default:main; origin/main is 1 behind) ' "$A/pregate.out" || fail 'bare run console base'
grep -q '^PRE-GATE PASS base=main ' "$A/.pregate-logs/0-verdict.log" || fail 'bare run verdict base'
! grep -qE ':tests:browser-tests:|co\.x\.BatchBrowserTest' "$A/pregate-argv.log" || fail 'bare run launched browser work'
ok 'bare base is the local main ahead of origin/main; explicit origin/main still plans the batch (#757)'

# CI's checkout carries origin/main and no local main: the default falls back, and with neither
# ref the run refuses before any mutation instead of guessing a base.
O="$T/origin-only"; pgres::_fixture "$O"
(cd "$O" && git add -A && git commit -qm 'fixture tree' && git update-ref refs/remotes/origin/main HEAD && git branch -M trunk)
! git -C "$O" show-ref --verify --quiet refs/heads/main || fail 'origin-only fixture still has a local main'
printf '// lane\n' >> "$O/modules/auth/src/main/kotlin/co/x/Auth.kt"
(cd "$O" && bash scripts/pregate.sh --plan) > "$T/origin-only.plan" || fail 'bare plan without a local main'
grep -q '^base=origin/main (default:origin/main) ' "$T/origin-only.plan" || fail "fallback base: $(head -1 "$T/origin-only.plan")"
grep -qx 'modules/auth/src/main/kotlin/co/x/Auth.kt' "$T/origin-only.plan" || fail 'fallback plan lost the lane diff'
grep -qx 'current-main comparison=unavailable' "$T/origin-only.plan" || fail 'fallback claimed a local-main comparison'
git -C "$O" update-ref -d refs/remotes/origin/main
rc=0; (cd "$O" && XDG_CACHE_HOME="$O/.fixture-cache" bash scripts/pregate.sh > "$T/no-base.out" 2>&1) || rc=$?
[ "$rc" -eq 2 ] && [ ! -e "$O/.pregate-logs" ] && [ ! -e "$O/pregate-argv.log" ] || fail "no base ref: exit=$rc or state mutated"
ok 'without a local main the default is origin/main; with neither ref the run refuses (#757)'

# Gradle invocations the stand-in recorded; a run that stopped before any has no log.
argv_lines() { if [ -f "$1" ]; then wc -l < "$1"; else echo 0; fi; }
for stage in 0 1 2 2b 3 4; do
  X="$T/failure-$stage"; pgres::_fixture "$X" "fail-$stage"
  # Stage 0 fails on known vulnerabilities behind a changed dependency file (#797).
  [ "$stage" != 0 ] || pgres::_fixture_deps "$X" findings gradle/libs.versions.toml
  rc=0; run_fixture "$X" || rc=$?
  [ "$rc" -eq 1 ] || fail "failure-$stage did not FAIL"
  rd="$(run_dir "$X")"
  expected=0; seen=0
  for later in 0 1 2 2b 3 4; do
    [ "$later" = 0 ] || expected=$((expected + 1)) # stage 0 is not a Gradle invocation
    if [ "$later" = "$stage" ]; then seen=1; break; fi
  done
  [ "$seen" -eq 1 ] || fail 'fixture stage missing'
  [ "$(argv_lines "$X/pregate-argv.log")" -eq "$expected" ] || fail "fail-fast scheduled after $stage"
  for later in 0 1 2 2b 3 4; do
    if [ "$seen" -eq 2 ]; then
      grep -q "stage=stage-$later status=not-run exit=125 reason=after-$stage" "$rd/MANIFEST.txt" || fail "later stage $later not marked after $stage"
    fi
    [ "$later" != "$stage" ] || seen=2
  done
  grep -q '^PRE-GATE FAIL' "$X/.pregate-logs/0-verdict.log" || fail 'failed verdict missing'
  test -f "$rd/$(case "$stage" in 0) echo 0-deps-scan.log;; 1) echo 1-lint.log;; 2) echo 2-touched-modules.log;; 2b) echo 2b-tests-modules.log;; 3) echo 3-guards.log;; 4) echo 4-compile-all-tests.log;; esac)" || fail 'failed log not retained'
  case "$stage" in
    0) grep -q '^stage=stage-0 status=executed exit=1 reason=findings$' "$rd/MANIFEST.txt" || fail 'original stage exit lost' ;;
    *) grep -q "stage=stage-$stage status=executed exit=8" "$rd/MANIFEST.txt" || fail 'original stage exit lost' ;;
  esac
  ok "failure at stage $stage preserves evidence and stops scheduling"
  D="$T/diagnostic-$stage"; pgres::_fixture "$D" "fail-$stage"
  [ "$stage" != 0 ] || pgres::_fixture_deps "$D" findings gradle/libs.versions.toml
  rc=0; run_fixture "$D" --continue-on-failure || rc=$?
  [ "$rc" -eq 1 ] && [ "$(argv_lines "$D/pregate-argv.log")" -eq 5 ] || fail "diagnostic continuation after $stage"
  grep -q '^PRE-GATE FAIL.*diagnostic=1' "$D/.pregate-logs/0-verdict.log" || fail 'diagnostic promoted to PASS'
  ok "diagnostic stage $stage attempts later stages and stays FAIL"
done

X="$T/snapshot-failure"; pgres::_fixture "$X" snapshot-fail
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] && [ "$(wc -l < "$X/pregate-argv.log")" -eq 2 ] || fail 'snapshot failure did not stop scheduling'
rd="$(run_dir "$X")"
grep -q 'SNAPSHOT-FAILED' "$rd/MANIFEST.txt" || fail 'snapshot failure missing'
grep -q '^PRE-GATE FAIL.*mod=0.*snap=1' "$X/.pregate-logs/0-verdict.log" || fail 'snapshot failure overwrote Gradle exit'
ok 'snapshot failure refuses PASS and stops later stages'

# Exact provenance + complete live guard cases save the auth selections. #995: the expected
# numbers are derived from the registry (151, 10 of them auth, when inventory 995 landed), never
# typed; the saving stays the difference of two measured counts.
registry_total="$(source "$ROOT/scripts/pregate-plan-lib.sh"; n=0; for m in "${!GUARDS[@]}"; do for c in ${GUARDS[$m]}; do n=$((n + 1)); done; done; echo "$n")"
registry_auth="$(source "$ROOT/scripts/pregate-plan-lib.sh"; set -- ${GUARDS[":modules:auth"]}; echo "$#")"
[ "$registry_auth" -ge 4 ] && [ "$registry_total" -gt "$registry_auth" ] \
  || fail "registry read vacuous: total=$registry_total auth=$registry_auth"
for mode in covered cached helper missing-xml missing-line ambiguous skipped covered-fail malformed partial failed-xml; do
  X="$T/guards-$mode"; pgres::_fixture "$X" "$mode"
  rc=0; run_fixture "$X" --continue-on-failure || rc=$?
  rd="$(run_dir "$X")"
  guard_cmd="$(sed -n '/co.datapipelines.integration.ArchitectureGuardTest/p' "$X/pregate-argv.log")"
  [ -n "$guard_cmd" ] || fail "remaining module guards lost: $mode"
  if [ "$mode" = covered ]; then
    [ "$rc" -eq 0 ] || fail 'fresh covered fixture red'
    [[ "$guard_cmd" != *co.datapipelines.auth.ScopeMatrixSpecDriftTest* ]] || fail 'covered auth guards repeated'
    grep -q 'covered module=:modules:auth.*stage=2 evidence=2/modules/auth/' "$rd/GUARD-COVERAGE.txt" || fail 'covering evidence missing'
    count="$(printf '%s\n' "$guard_cmd" | awk '{for(i=1;i<=NF;i++)if($i=="--tests")n++}END{print n}')"
    [ "$count" -eq $((registry_total - registry_auth)) ] \
      || fail "unexpected guard count after covering auth: $count, registry $registry_total minus auth $registry_auth"
    # Compare against an observed baseline recording from the identical fixture.
    B="$T/guards-baseline"; pgres::_fixture "$B" "$mode"
    cat >> "$B/scripts/pregate-results-lib.sh" <<'BASELINE'
pgres::guards_covered() { return 1; }
BASELINE
    run_fixture "$B" || fail 'recording baseline red'
    baseline="$(sed -n '/co.datapipelines.integration.ArchitectureGuardTest/p' "$B/pregate-argv.log" | awk '{for(i=1;i<=NF;i++)if($i=="--tests")n++}END{print n}')"
    [ "$baseline" -eq "$registry_total" ] || fail "baseline inventory $baseline, registry holds $registry_total"
    [ $((baseline - count)) -eq "$registry_auth" ] || fail "covered saving $((baseline - count)) is not the $registry_auth auth guards"
    echo "  guard selections observed: baseline=$baseline optimized=$count (same stage-2 coverage)"
  else
    [[ "$guard_cmd" == *co.datapipelines.auth.ScopeMatrixSpecDriftTest* ]] || fail "unsafe guard omission: $mode"
    [ ! -e "$rd/GUARD-COVERAGE.txt" ] || fail "unsafe covering evidence: $mode"
  fi
  ok "guard coverage disposition: $mode"
done

# Cached results never qualify, including UP-TO-DATE and all other non-fresh statuses.
X="$T/guards-uptodate"; pgres::_fixture "$X" cached
sed -i 's/test FROM-CACHE/test UP-TO-DATE/' "$X/gradlew"
run_fixture "$X" || fail 'UP-TO-DATE fixture'
grep -q 'co.datapipelines.auth.ScopeMatrixSpecDriftTest' "$X/pregate-argv.log" || fail 'UP-TO-DATE omitted guards'
ok 'UP-TO-DATE retains guards'

# The current integration guards cannot all be covered by product stage 2. Exercise
# the empty-guard executor branch with a deliberately product-only fixture inventory.
X="$T/all-covered"; pgres::_fixture "$X" covered
cat >> "$X/scripts/pregate-plan-lib.sh" <<'INVENTORY'
GUARDS=([":modules:auth"]="co.datapipelines.auth.ScopeMatrixSpecDriftTest co.datapipelines.auth.PublicPathsTest co.datapipelines.auth.RoleMatrixTest co.datapipelines.auth.PermissionResolutionTest")
INVENTORY
run_fixture "$X" || fail 'all-covered fixture'
[ "$(wc -l < "$X/pregate-argv.log")" -eq 4 ] || fail 'all-covered launched empty Gradle'
rd="$(run_dir "$X")"
grep -q '^stage=stage-3 status=covered exit=0 reason=covered-by-stage-2' "$rd/MANIFEST.txt" || fail 'all-covered disposition missing'
grep -q '^stage=3 command=(none)' "$rd/COMMANDS.txt" || fail 'empty actual command missing'
ok 'all-covered stage records coverage and launches no Gradle'

# Function-level clock injection only in copied fixture source: 14 deterministic ticks
# (start, two per stage for the six stages 0 1 2 2b 3 4, finish).
X="$T/timing"; pgres::_fixture "$X"
cat >> "$X/scripts/pregate-results-lib.sh" <<'CLOCK'
pgres::now_ms() {
  local clock_file="$ROOT/.clock-fixture" tick=0
  [ ! -f "$clock_file" ] || tick="$(cat "$clock_file")"
  tick=$((tick + 100)); printf '%s\n' "$tick" > "$clock_file"; printf '%s\n' "$tick"
}
CLOCK
run_fixture "$X" || fail 'timing fixture'
rd="$(run_dir "$X")"
[ "$(grep -c '^timing stage=.* elapsed_ms=100$' "$rd/MANIFEST.txt")" -eq 6 ] || fail 'stage timing accounting'
grep -q '^timing stage=total elapsed_ms=1300$' "$rd/MANIFEST.txt" || fail 'total elapsed accounting'
grep -q '^PRE-GATE PASS.*elapsed_ms=1300' "$X/.pregate-logs/0-verdict.log" || fail 'verdict total timing'
ok 'deterministic stage and total timing includes bookkeeping overhead'

X="$T/final-write-failure"; pgres::_fixture "$X"
cat >> "$X/scripts/pregate-results-lib.sh" <<'FINALWRITE'
pgres::manifest_verdict() { return 1; }
FINALWRITE
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail 'final manifest failure promoted to PASS'
grep -q '^PRE-GATE FAIL.*snap=1' "$X/.pregate-logs/0-verdict.log" || fail 'final manifest failure not accounted'
ok 'final manifest failure cannot publish PASS'

# Preview under contention must leave prior evidence and the holder record byte-identical.
export XDG_CACHE_HOME="$P/.fixture-cache"
(
  verification::lock preview-holder "$T"
  cp "$XDG_CACHE_HOME/datapipelines/verification-holder.0.txt" "$T/holder-before"
  cp -a "$P/.pregate-logs" "$T/evidence-before"
  cp "$P/pregate-argv.log" "$T/argv-before"
  (cd "$P" && bash scripts/pregate.sh --plan HEAD 9>&- > "$T/locked-preview") || fail 'preview took heavy-work lock'
  cmp "$T/holder-before" "$XDG_CACHE_HOME/datapipelines/verification-holder.0.txt" || fail 'preview overwrote holder'
  [ ! -e "$XDG_CACHE_HOME/datapipelines/verification-holder.1.txt" ] || fail 'preview took a second slot'
  diff -qr "$T/evidence-before" "$P/.pregate-logs" || fail 'preview wrote or pruned evidence'
  cmp "$T/argv-before" "$P/pregate-argv.log" || fail 'preview launched Gradle'
)
ok 'preview during contention preserves evidence, pruning and holder record'

# Dangling symlinks are still symlinks, even though -e reports false.
X="$T/dangling"; mkdir -p "$X"
ln -s "$T/absent-outside-root" "$X/runs"
if pgres::prune_runs "$X" none > "$T/dangling.out" 2>&1; then fail 'dangling runs symlink accepted'; fi
ok 'dangling runs-root symlink is refused'

X="$T/coverage-write-failure"; pgres::_fixture "$X" covered-bookkeeping
rc=0; run_fixture "$X" --continue-on-failure || rc=$?
[ "$rc" -eq 1 ] || fail 'guard accounting failure promoted to PASS'
guard_cmd="$(sed -n '/co.datapipelines.integration.ArchitectureGuardTest/p' "$X/pregate-argv.log")"
[[ "$guard_cmd" == *co.datapipelines.auth.ScopeMatrixSpecDriftTest* ]] || fail 'guard accounting failure still omitted guards'
ok 'failed covering-record write retains guards in diagnostics and refuses PASS'

# ---- #1004: buildSrc's tests in the lane check, preview and run ------------------------------
# The always-run classes are read from the registry the fixtures run with, never typed here.
read -r -a bs_classes <<< "$(source "$ROOT/scripts/pregate-plan-lib.sh"; printf '%s' "${GUARDS[":buildSrc"]-}")"
[ "${#bs_classes[@]}" -ge 3 ] || fail "#1004: buildSrc registry read vacuous: [${bs_classes[*]}]"
bs_filtered=":buildSrc:cleanTest :buildSrc:test$(printf ' --tests %s' "${bs_classes[@]}") "
bs_unfiltered=' :buildSrc:cleanTest :buildSrc:test --continue '
bs_plan() { (cd "$1" && bash scripts/pregate.sh --plan HEAD) > "$2" || fail "#1004: plan exit in $1"; }
bs_stage() { sed -n "s/^stage=$2 command=//p" "$1"; }
# (a) A diff that touches no trigger path: stage 3 carries the filtered classes, stage 2 no buildSrc.
X="$T/bs-plan-none"; pgres::_fixture "$X"
bs_plan "$X" "$T/bs-plan-none.txt"
[[ "$(bs_stage "$T/bs-plan-none.txt" 3)" == "./gradlew $bs_filtered"* ]] || fail "#1004: stage 3 lacks the filtered buildSrc classes: $(bs_stage "$T/bs-plan-none.txt" 3 | cut -c1-200)"
[[ "$(bs_stage "$T/bs-plan-none.txt" 2)" != *':buildSrc:'* ]] || fail '#1004: a diff with no trigger path planned buildSrc in stage 2'
grep -qx 'buildsrc-tests: always-run classes only (stage 3) — no buildSrc/, gradle/libs.versions.toml or gradle/verification-metadata.xml change' \
  "$T/bs-plan-none.txt" || fail '#1004: no-trigger decision line'
# Paths beside the triggers trigger nothing.
for near in docs/buildSrc/notes.md gradle/other.txt buildSrcX/a.kt; do
  mkdir -p "$X/$(dirname "$near")"; printf 'x\n' > "$X/$near"
done
bs_plan "$X" "$T/bs-plan-near.txt"
[[ "$(bs_stage "$T/bs-plan-near.txt" 2)" != *':buildSrc:'* ]] || fail '#1004: a path beside a trigger planned the unfiltered buildSrc run'
ok '#1004 preview, no trigger: stage 3 runs the always-run buildSrc classes, stage 2 none (near paths included)'
# (b) Each trigger path alone: stage 2 runs buildSrc unfiltered; stage 3 still lists the classes,
# under the conditional heading, because the preview never decides coverage.
for trigger in buildSrc/src/main/kotlin/CommonConventionsPlugin.kt gradle/libs.versions.toml gradle/verification-metadata.xml; do
  X="$T/bs-plan-${trigger//\//-}"; pgres::_fixture "$X"
  printf '\n' >> "$X/$trigger"
  bs_plan "$X" "$T/bs-plan-trigger.txt"
  [[ " $(bs_stage "$T/bs-plan-trigger.txt" 2) " == *"$bs_unfiltered"* ]] || fail "#1004: $trigger: stage 2 lacks the unfiltered buildSrc run: $(bs_stage "$T/bs-plan-trigger.txt" 2)"
  [[ "$(bs_stage "$T/bs-plan-trigger.txt" 3)" == "./gradlew $bs_filtered"* ]] || fail "#1004: $trigger: stage 3 dropped the buildSrc classes in the preview"
  sed -n '/^guards (omission conditional/,/^deps-scan:/p' "$T/bs-plan-trigger.txt" | grep -qx ":buildSrc ${bs_classes[*]}" \
    || fail "#1004: $trigger: the buildSrc classes are not under the conditional heading"
  grep -qx "buildsrc-tests: full (stage 2, unfiltered) — $trigger" "$T/bs-plan-trigger.txt" || fail "#1004: $trigger: decision line"
done
ok '#1004 preview, each trigger path alone: unfiltered buildSrc in stage 2, classes still listed for stage 3'

# (c) The run, covered: the unfiltered run exited 0 in THIS run and its retained XML holds every class.
X="$T/bs-run-covered"; pgres::_fixture "$X"
printf '\n' >> "$X/buildSrc/src/main/kotlin/CommonConventionsPlugin.kt"
run_fixture "$X" || fail "#1004: covered run red: $(tail -n 3 "$X/pregate.out")"
rd="$(run_dir "$X")"
grep -qF -- "$bs_unfiltered" "$X/pregate-quoted.log" || fail '#1004: stage 2 did not run buildSrc unfiltered'
stage3="$(sed -n '/co.datapipelines.integration.ArchitectureGuardTest/p' "$X/pregate-argv.log")"
[ -n "$stage3" ] || fail '#1004: covered run: the remaining guards were lost'
[[ "$stage3" != *':buildSrc:'* ]] || fail '#1004: covered run: stage 3 repeated buildSrc'
for c in "${bs_classes[@]}"; do [[ " $stage3 " != *" $c "* ]] || fail "#1004: covered run: stage 3 repeated $c"; done
grep -qx "covered module=:buildSrc classes=${bs_classes[*]} stage=2 evidence=2/buildSrc/build/test-results/test" "$rd/GUARD-COVERAGE.txt" \
  || fail "#1004: covered run: no buildSrc covered line: $(cat "$rd/GUARD-COVERAGE.txt" 2>/dev/null)"
[ "$(grep -c 'module=:buildSrc' "$rd/GUARD-COVERAGE.txt")" -eq 1 ] || fail '#1004: covered run: not exactly one buildSrc line'
ok '#1004 run, covered: stage 3 carries no buildSrc class and GUARD-COVERAGE names the classes and the stage-2 evidence'

# (d) The run, not covered: stage 2 failed (a diagnostic run that continues), the retained XML lacks
# one class, or the status line is FROM-CACHE. Stage 3 runs the filtered command; no buildSrc line.
for mode in buildsrc-fail buildsrc-missing buildsrc-cached; do
  X="$T/bs-run-$mode"; pgres::_fixture "$X" "$mode"
  printf '\n' >> "$X/buildSrc/src/main/kotlin/CommonConventionsPlugin.kt"
  rc=0; run_fixture "$X" --continue-on-failure || rc=$?
  rd="$(run_dir "$X")"
  case "$mode" in
    buildsrc-fail) [ "$rc" -eq 1 ] && grep -q '^PRE-GATE FAIL.*mod=1 .*diagnostic=1' "$X/.pregate-logs/0-verdict.log" \
                     || fail "#1004: $mode: expected a FAIL with mod=1, rc=$rc" ;;
    *) [ "$rc" -eq 0 ] || fail "#1004: $mode: run red: $(tail -n 3 "$X/pregate.out")" ;;
  esac
  stage3="$(sed -n '/co.datapipelines.integration.ArchitectureGuardTest/p' "$X/pregate-quoted.log")"
  [[ "$stage3" == "./gradlew $bs_filtered"* ]] || fail "#1004: $mode: stage 3 did not run the filtered buildSrc command"
  ! grep -q 'module=:buildSrc' "$rd/GUARD-COVERAGE.txt" 2>/dev/null || fail "#1004: $mode: unsafe buildSrc covered line"
  ok "#1004 run, not covered ($mode): stage 3 runs the filtered buildSrc command and records no coverage"
done
echo '  pregate efficiency self-test: PASS'

# ---- #797: stage 0, the dependency scan, in both directions --------------------------------
# The scanner is the fixture's recording stand-in (pgres::_write_scan_standin): never the real
# scripts/vuln-scan.sh, never the network. vuln-scan-calls.log is its invocation marker.
verdict() { tail -n 1 "$1/.pregate-logs/0-verdict.log"; }
skip_line='deps-scan: skip — no dependency file changed (gradle.lockfile, gradle/libs.versions.toml, gradle/verification-metadata.xml)'

# (i) no dependency file changed: skipped with its line, scan=0, PASS, the scanner never invoked.
X="$T/deps-none"; pgres::_fixture "$X"
run_fixture "$X" || fail "deps (i): an unchanged dependency set did not PASS: $(tail -n 3 "$X/pregate.out")"
rd="$(run_dir "$X")"
grep -qx 'stage=stage-0 status=skipped exit=0 reason=no-dependency-change' "$rd/MANIFEST.txt" || fail 'deps (i): manifest is not skipped/no-dependency-change'
[[ "$(verdict "$X")" == 'PRE-GATE PASS '*' scan=0 lint=0 '* ]] || fail "deps (i): verdict $(verdict "$X")"
grep -qF '  0 deps-scan skipped — no dependency file changed' "$X/pregate.out" || fail 'deps (i): no explicit skip line'
grep -qxF "$skip_line" "$rd/PLAN.txt" || fail 'deps (i): plan lacks the skip decision'
[ ! -e "$X/vuln-scan-calls.log" ] || fail 'deps (i): the scanner ran with no dependency change'
ok 'deps (i): no dependency change → stage 0 skipped with its line, scan=0, PASS, scanner not invoked'

# (ii) the catalog and a lockfile changed, scan clean: executed once, scan=0, PASS. The trigger
# names BOTH files, so a trigger that ignores either one fails this case by name.
X="$T/deps-clean"; pgres::_fixture "$X"
pgres::_fixture_deps "$X" clean gradle/libs.versions.toml modules/auth/gradle.lockfile
run_fixture "$X" || fail "deps (ii): a clean scan did not PASS: $(tail -n 3 "$X/pregate.out")"
rd="$(run_dir "$X")"
grep -qxF 'deps-scan: run — gradle/libs.versions.toml, modules/auth/gradle.lockfile' "$rd/PLAN.txt" \
  || fail "deps (ii): trigger decision: $(grep '^deps-scan:' "$rd/PLAN.txt")"
grep -qx 'stage=stage-0 status=executed exit=0 reason=completed' "$rd/MANIFEST.txt" || fail 'deps (ii): manifest'
[[ "$(verdict "$X")" == 'PRE-GATE PASS '*' scan=0 lint=0 '* ]] || fail "deps (ii): verdict $(verdict "$X")"
[ "$(argv_lines "$X/vuln-scan-calls.log")" -eq 1 ] || fail 'deps (ii): the scanner did not run exactly once'
[ "$(sed -n 's/^stage=0 command=//p' "$rd/COMMANDS.txt")" = "$(cat "$X/vuln-scan-calls.log")" ] \
  || fail 'deps (ii): recorded and actual scan commands differ'
grep -qF 'No issues found' "$rd/0-deps-scan.log" || fail 'deps (ii): stage log not retained in the run directory'
grep -qF '  0 deps-scan PASS' "$X/pregate.out" || fail 'deps (ii): no PASS line'
[ "$(argv_lines "$X/pregate-argv.log")" -eq 5 ] || fail 'deps (ii): the Gradle stages did not all run after a clean scan'
ok 'deps (ii): catalog + lockfile changed, clean → executed once before lint, scan=0, PASS'

# (iii) known vulnerabilities: scan=1, FAIL, the OSV table in the run directory, nothing after.
X="$T/deps-findings"; pgres::_fixture "$X"
pgres::_fixture_deps "$X" findings modules/auth/gradle.lockfile
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail "deps (iii): findings exit $rc"
rd="$(run_dir "$X")"
[[ "$(verdict "$X")" == 'PRE-GATE FAIL '*' scan=1 lint=125 mod=125 '* ]] || fail "deps (iii): verdict $(verdict "$X")"
grep -qx 'stage=stage-0 status=executed exit=1 reason=findings' "$rd/MANIFEST.txt" || fail 'deps (iii): manifest'
grep -qF 'GHSA-fixt-ure0-0001' "$rd/0-deps-scan.log" || fail 'deps (iii): the OSV table is not in the run directory stage log'
grep -qF "  0 deps-scan FAIL — known vulnerabilities; the OSV table is in the stage log: $rd/0-deps-scan.log" "$X/pregate.out" \
  || fail 'deps (iii): console does not name the table'
for later in 1 2 2b 3 4; do
  grep -qx "stage=stage-$later status=not-run exit=125 reason=after-0 elapsed_ms=0" "$rd/MANIFEST.txt" || fail "deps (iii): stage $later not marked after 0"
done
[ ! -e "$X/pregate-argv.log" ] || fail 'deps (iii): Gradle launched after a scan FAIL'
ok 'deps (iii): findings → scan=1, FAIL, OSV table in the run directory, later stages not-run after-0'

# (iv) no verdict (scanner error / broken environment): scan=2, FAIL — never a pass.
X="$T/deps-error"; pgres::_fixture "$X"
pgres::_fixture_deps "$X" error gradle/verification-metadata.xml
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail "deps (iv): error exit $rc"
rd="$(run_dir "$X")"
[[ "$(verdict "$X")" == 'PRE-GATE FAIL '*' scan=2 lint=125 '* ]] || fail "deps (iv): verdict $(verdict "$X")"
grep -qx 'stage=stage-0 status=executed exit=2 reason=no-verdict' "$rd/MANIFEST.txt" || fail 'deps (iv): manifest'
grep -qF '  0 deps-scan FAIL — no verdict: scanner error or broken environment (exit 2; never a pass)' "$X/pregate.out" || fail 'deps (iv): console'
ok 'deps (iv): scanner error → scan=2, FAIL (verification metadata alone triggers)'

# (v) offline: the gate's fail-soft skip — scan=200, skipped/offline, PASS, the WARNING echoed.
X="$T/deps-offline"; pgres::_fixture "$X"
pgres::_fixture_deps "$X" offline gradle/libs.versions.toml
run_fixture "$X" || fail "deps (v): offline did not PASS: $(tail -n 3 "$X/pregate.out")"
rd="$(run_dir "$X")"
[[ "$(verdict "$X")" == 'PRE-GATE PASS '*' scan=200 lint=0 '* ]] || fail "deps (v): verdict $(verdict "$X")"
grep -qx 'stage=stage-0 status=skipped exit=200 reason=offline' "$rd/MANIFEST.txt" || fail 'deps (v): manifest'
grep -qF '  0 deps-scan !! SKIPPED — offline (fail-soft by design; NOT a clean result' "$X/pregate.out" || fail 'deps (v): skip line'
grep -qF '      vuln-scan: WARNING — osv.dev unreachable (fixture stand-in)' "$X/pregate.out" || fail 'deps (v): WARNING not echoed'
[ "$(argv_lines "$X/pregate-argv.log")" -eq 5 ] || fail 'deps (v): an offline skip stopped later stages'
ok 'deps (v): offline → scan=200, skipped reason=offline, PASS, WARNING echoed'

# (vi) --plan prints the trigger decision with and without a dependency change, runs nothing.
X="$T/deps-plan"; pgres::_fixture "$X"
# Look-alikes the anchors must refuse: neither is a dependency file.
printf 'x\n' > "$X/gradle/libs.versions.toml.orig"; printf 'x\n' > "$X/modules/auth/old.gradle.lockfile"
(cd "$X" && bash scripts/pregate.sh --plan HEAD) > "$T/deps-plan-none" || fail 'deps (vi): plan without a change'
grep -qxF "$skip_line" "$T/deps-plan-none" || fail "deps (vi): look-alikes triggered: $(grep '^deps-scan:' "$T/deps-plan-none")"
grep -qx 'stage=0 command=(none)' "$T/deps-plan-none" || fail 'deps (vi): planned a scan with no change'
pgres::_fixture_deps "$X" findings gradle/libs.versions.toml
(cd "$X" && bash scripts/pregate.sh --plan HEAD) > "$T/deps-plan-catalog" || fail 'deps (vi): plan with a change'
grep -qxF 'deps-scan: run — gradle/libs.versions.toml' "$T/deps-plan-catalog" \
  || fail "deps (vi): catalog trigger: $(grep '^deps-scan:' "$T/deps-plan-catalog")"
grep -qx 'stage order: 0 1 2 2b 3 4' "$T/deps-plan-catalog" || fail 'deps (vi): stage order'
grep -qx 'stage=0 command=./scripts/vuln-scan.sh ' "$T/deps-plan-catalog" || fail 'deps (vi): planned scan command'
[ ! -e "$X/vuln-scan-calls.log" ] && [ ! -e "$X/.pregate-logs" ] && [ ! -e "$X/pregate-argv.log" ] || fail 'deps (vi): --plan ran something'
ok 'deps (vi): --plan names the trigger decision both ways and runs nothing; look-alike paths do not trigger'
echo '  dependency-scan stage self-test: PASS'

# ---- #773: a failed stage names its crashed test JVM's HotSpot report ------------------------
crash_free() { # the output carries none of the crash lines
  ! grep -qE 'CRASHED|crash report|older reports exist|no HotSpot report' "$1"
}

# 134: HotSpot's handler wrote the report; the stage output names module, path, both lines.
X="$T/crash-134"; pgres::_fixture "$X" crash
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail "crash (134): exit $rc"
rd="$(run_dir "$X")"
grep -qF '    a test worker CRASHED (exit value 134) — not a test failure (see DEVELOPMENT.md §9.4)' "$X/pregate.out" || fail 'crash (134): CRASHED sentence'
grep -qF '    crash report  module=auth  path=modules/auth/build/hs_err/hs_err_pid4242.log' "$X/pregate.out" || fail 'crash (134): module and path'
grep -qF '      #  SIGSEGV (0xb) at pc=0x00007f3a1c2d3e4f, pid=4242, tid=4243' "$X/pregate.out" || fail 'crash (134): signal line'
grep -qF '      # C  [libduckdb_java.so+0x1234]' "$X/pregate.out" || fail 'crash (134): frame line'
! grep -q 'FIXTURE_ENV_SENTINEL' "$X/pregate.out" || fail 'crash (134): printed the report beyond its bounded lines'
! grep -q 'no HotSpot report' "$X/pregate.out" || fail 'crash (134): claimed no report'
grep -qF 'path=modules/auth/build/hs_err/hs_err_pid4242.log' "$rd/stage-2.crash-reports.txt" || fail 'crash (134): run directory lacks the crash lines'
[[ "$(verdict "$X")" == 'PRE-GATE FAIL '*' mod=1 '* ]] || fail "crash (134): verdict $(verdict "$X")"
ok 'crash (134): the failure names module auth, the report path, its signal and frame lines, and CRASHED'

# 139: an unhandled SIGSEGV leaves no report, and the stage says so.
X="$T/crash-139"; pgres::_fixture "$X" crash-139
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail "crash (139): exit $rc"
grep -qF '    a test worker CRASHED (exit value 139) — not a test failure' "$X/pregate.out" || fail 'crash (139): CRASHED sentence'
grep -qF '    no HotSpot report — an unhandled SIGSEGV (exit 139) leaves none; DEVELOPMENT.md §9.4' "$X/pregate.out" || fail 'crash (139): §9.4 sentence'
! grep -q 'crash report  module=' "$X/pregate.out" || fail 'crash (139): attributed a report'
ok 'crash (139): no report → the §9.4 sentence'

# A report older than the step is counted, never attributed, never deleted.
X="$T/crash-stale"; pgres::_fixture "$X" fail
stale="$X/modules/auth/build/hs_err/hs_err_pid1111.log"
mkdir -p "$(dirname "$stale")"
printf '#  SIGSEGV (0xb) at pc=0x1, pid=1111, tid=1112\n# Problematic frame:\n# C  [libstale.so+0x1]\n' > "$stale"
touch -d '2026-01-01 00:00:00' "$stale"
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] || fail "crash (stale): exit $rc"
grep -qF '    older reports exist, not from this step: 1' "$X/pregate.out" || fail 'crash (stale): older count'
! grep -qE 'hs_err_pid1111|libstale|CRASHED|no HotSpot report' "$X/pregate.out" || fail 'crash (stale): the earlier report was attributed'
[ -f "$stale" ] || fail 'crash (stale): the earlier report was deleted'
ok 'crash (stale): a report from before the step is counted, not attributed, and kept'

# A genuine failure and a green run with no report print nothing extra.
X="$T/crash-none"; pgres::_fixture "$X" fail
rc=0; run_fixture "$X" || rc=$?
[ "$rc" -eq 1 ] && crash_free "$X/pregate.out" || fail 'crash (none): a plain test failure printed crash lines'
rd="$(run_dir "$X")"; [ ! -e "$rd/stage-2.crash-reports.txt" ] || fail 'crash (none): wrote a crash record'
crash_free "$T/deps-none/pregate.out" || fail 'crash (none): a green run printed crash lines'
ok 'crash (none): a failure without a report, and a green run, print nothing extra'

# The helper itself (the one definition gate.sh calls too): an EQUAL mtime is the step's —
# find -newer is strict and drops a report written in the marker's clock tick; tests/* modules
# are searched; a symlinked report is never read; a missing marker attributes nothing.
source "$ROOT/scripts/lib/gate-stages.sh"
H="$T/crash-helper"; mkdir -p "$H/modules/web/build/hs_err" "$H/tests/integration-tests/build/hs_err"
: > "$H/start"
printf '#  Internal Error (fixture.cpp:1), pid=7, tid=8\n# Problematic frame:\n# V  [libjvm.so+0x7]\n' > "$H/tests/integration-tests/build/hs_err/hs_err_pid7.log"
touch -r "$H/start" "$H/tests/integration-tests/build/hs_err/hs_err_pid7.log"
# Creating a report can leave its directory newer than the marker; force that case (#853).
touch -d '+1 second' "$H/tests/integration-tests/build/hs_err"
printf '#  SIGBUS (0x7) at pc=0x2\nLINKED_REPORT_SENTINEL\n' > "$T/outside-report.log"
ln -s "$T/outside-report.log" "$H/modules/web/build/hs_err/hs_err_pid9.log"
helper_out="$(gate_crash_reports "$H/start" "$H")" || fail 'helper: an equal-mtime report was not attributed'
[ -z "$(find "$H/tests/integration-tests/build/hs_err" -type f -newer "$H/start")" ] || fail 'helper: the equal-mtime premise did not hold'
[[ "$helper_out" == *'module=integration-tests  path=tests/integration-tests/build/hs_err/hs_err_pid7.log'* ]] || fail "helper: tests/* report: $helper_out"
[[ "$helper_out" == *'#  Internal Error (fixture.cpp:1), pid=7, tid=8'* && "$helper_out" == *'# V  [libjvm.so+0x7]'* ]] || fail 'helper: Internal Error lines'
[[ "$helper_out" != *SIGBUS* && "$helper_out" != *hs_err_pid9* ]] || fail 'helper: followed a symlinked report'
rc=0; helper_out="$(gate_crash_reports "$H/no-such-marker" "$H")" || rc=$?
[ "$rc" -eq 1 ] && [[ "$helper_out" == *'start marker'*'missing — no report attributed'* ]] || fail 'helper: a missing marker attributed reports'
ok 'crash helper: equal mtime attributed (find -newer would not), tests/* searched, symlinks and missing markers refused'

# ---- #132: gate_crashed: tests that print a crash word are not tooling crashes ---------------
# A weak token (NoSuchFileException, EOFException, OutOfMemoryError) is a crash UNLESS a fresh
# (not older than the step's marker), parseable JUnit XML of the step carries it in a
# <failure>/<error>; a strong token (worker exit value, daemon disappeared) is always a crash.
# A line GATE_CRASH_IGNORED_LINES matches whole is no signature at all (#1173, C24 to C49).
# Every case runs; the block fails at its end on any RED or when fewer than 49 cases ran.
G="$T/crash-word"; mkdir -p "$G"
gc_ids=''; gc_red=0
gc_check() { # gc_check <case> <expected> <actual>
  gc_ids="$gc_ids ${1%%[a-z]}"
  if [ "$2" = "$3" ]; then ok "#132 $1: $2"; else echo "  RED  #132 $1: expected $2, got $3" >&2; gc_red=$((gc_red + 1)); fi
}
gc_rc() { # prints crash | nocrash from a gate_crashed-style exit
  if "$@"; then echo crash; else echo nocrash; fi
}
gc_log() { # gc_log <file> <token-line>... — a Gradle failing-test log carrying the lines
  local f="$1"; shift
  {
    printf '> Task :modules:web:test\n\nFooTest > reads body FAILED\n'
    printf '    %s\n' "$@"
    printf '\n1 test completed, 1 failed\n\n> Task :modules:web:test FAILED\n\nFAILURE: Build failed with an exception.\n\n'
    printf "* What went wrong:\nExecution failed for task ':modules:web:test'.\n> There were failing tests. See the report at: file:///x/modules/web/build/reports/tests/test/index.html\n\nBUILD FAILED in 12s\n"
  } > "$f"
}
gc_xml() { # gc_xml <file> <failure|error|none> [<message> <text>] — one JUnit result file
  local f="$1" kind="$2" msg="${3:-}" text="${4:-}" fails=0 errs=0 body=''
  mkdir -p "$(dirname "$f")"
  case "$kind" in
    failure) fails=1; body="<failure message=\"$msg\" type=\"java.lang.AssertionError\">$text</failure>" ;;
    error) errs=1; body="<error message=\"$msg\" type=\"java.lang.Exception\">$text</error>" ;;
  esac
  printf '<?xml version="1.0" encoding="UTF-8"?>\n<testsuite name="co.x.FooTest" tests="1" skipped="0" failures="%s" errors="%s">\n  <testcase name="reads body" classname="co.x.FooTest" time="0.1">%s</testcase>\n</testsuite>\n' \
    "$fails" "$errs" "$body" > "$f"
}
gc_case() { # gc_case <name> → prints the case dir; marker <dir>/step.log.started touched FIRST
  local d="$G/$1"; mkdir -p "$d"; : > "$d/step.log.started"; echo "$d"
}
gc_res() { echo "$1/modules/web/build/test-results/test/TEST-co.x.FooTest.xml"; }
EOF_MSG='java.io.EOFException: unexpected end of stream'
EOF_TEXT='java.io.EOFException: unexpected end of stream
	at co.x.FooTest.readsBody(FooTest.kt:42)'
gc_crashed() { local d="$1"; shift; gc_rc gate_crashed "$d/step.log" "$d/step.log.started" "$d/modules" "$d/tests" "$d/buildSrc" "$@"; }

d="$(gc_case c1)"; printf 'java.io.EOFException\n' > "$d/step.log"
gc_check C1 crash "$(gc_rc gate_crashed "$d/step.log")"

d="$(gc_case c2)"; gc_log "$d/step.log" 'java.io.EOFException at FooTest.kt:42'
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gc_check C2 nocrash "$(gc_crashed "$d")"
c2="$d"

d="$(gc_case c3)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"; touch -d '-1 hour' "$(gc_res "$d")"
gc_check C3 crash "$(gc_crashed "$d")"

d="$(gc_case c4)"; cp "$c2/step.log" "$d/step.log"; gc_xml "$(gc_res "$d")" none
gc_check C4 crash "$(gc_crashed "$d")"
c4="$d"

d="$(gc_case c5)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$(gc_res "$d")" failure 'expected 200 but was 500' 'org.opentest4j.AssertionFailedError: expected 200 but was 500'
gc_check C5 crash "$(gc_crashed "$d")"

d="$(gc_case c6)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$T/c6-whole.xml" failure "$EOF_MSG" "$EOF_TEXT"
mkdir -p "$(dirname "$(gc_res "$d")")"; head -c 230 "$T/c6-whole.xml" > "$(gc_res "$d")"
grep -qF 'EOFException' "$(gc_res "$d")" || fail '#132 C6: the truncated XML lost the token (fixture premise)'
gc_check C6 crash "$(gc_crashed "$d")"

d="$(gc_case c7)"; cp "$c2/step.log" "$d/step.log"; printf 'Process worker finished with non-zero exit value 134\n' >> "$d/step.log"
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gc_check C7 crash "$(gc_crashed "$d")"

d="$(gc_case c8)"; cp "$c2/step.log" "$d/step.log"; printf 'Gradle build daemon disappeared unexpectedly\n' >> "$d/step.log"
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gc_check C8 crash "$(gc_crashed "$d")"

d="$(gc_case c9)"; gc_log "$d/step.log" 'java.io.EOFException at FooTest.kt:42' 'java.lang.OutOfMemoryError: Java heap space'
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gc_check C9 crash "$(gc_crashed "$d")"

nopy="$T/c10-bin"; mkdir -p "$nopy"; ln -s "$(command -v grep)" "$nopy/grep"
gc_check C10 crash "$( (PATH="$nopy"; gc_crashed "$c2") )"

out="$(gate_crash_explain "$c2/step.log" "$c2/step.log.started" "$c2")"
gc_check C11a empty "${out:-empty}"
out="$(gate_crash_explain "$c4/step.log" "$c4/step.log.started" "$c4")"
case "$out" in *'not a test-JVM abort'*) out=abort-line ;; esac
gc_check C11b abort-line "$out"

d="$(gc_case c12a)"; cp "$c2/step.log" "$d/step.log"; : > "$d/step.log.started"
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" failure "$EOF_MSG" "$EOF_TEXT"
gc_check C12a fail "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" online)"
d="$(gc_case c12b)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" none
gc_check C12b crash "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" online)"

GET_MSG='Could not GET resource: java.io.EOFException'
d="$(gc_case c13)"; gc_log "$d/step.log" 'Could not GET resource' 'java.io.EOFException'
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" failure "$GET_MSG" "$GET_MSG"
gc_check C13 fail "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" offline)"

d="$(gc_case c14)"; gc_log "$d/step.log" 'Could not GET resource' 'java.io.EOFException'
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" failure "$GET_MSG" "$GET_MSG"
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.BarTest.xml" failure 'expected 1 but was 2' 'org.opentest4j.AssertionFailedError: expected 1 but was 2'
gc_check C14 fail "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" offline)"

d="$(gc_case c15)"; gc_log "$d/step.log" 'Could not resolve org.example:probe:1.0'
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" failure 'Could not resolve org.example:probe:1.0' 'Could not resolve org.example:probe:1.0'
gc_check C15 skip "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" offline)"

# C16/C17: the gate classifies each invocation before the next one rewrites the result files.
d="$G/c16"; mkdir -p "$d"
: > "$d/one.log.started"; cp "$c2/step.log" "$d/one.log"; gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gate_after_invocation 1 "$d/one.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
: > "$d/two.log.started"; printf 'BUILD SUCCESSFUL in 3s\n' > "$d/two.log"; gc_xml "$(gc_res "$d")" none
gate_after_invocation 0 "$d/two.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C16 nocrash "$(gc_rc gate_crashed "$d/one.log")"

d="$G/c17"; mkdir -p "$d"
: > "$d/one.log.started"; printf 'java.io.EOFException\nBUILD FAILED in 1s\n' > "$d/one.log"
gate_after_invocation 1 "$d/one.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
: > "$d/two.log.started"; cp "$c2/step.log" "$d/two.log"; gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"
gate_after_invocation 1 "$d/two.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C17a crash "$(gc_rc gate_crashed "$d/one.log")"
gc_check C17b nocrash "$(gc_rc gate_crashed "$d/two.log")"

# C18: the stage runner must return (including the workstation child drain) before
# classification, and classification must precede publication of the stage result.
wiring="$(sed -n '/^run_stage() {/,/^}/p' "$ROOT/scripts/gate.sh" | awk '
  /^[[:space:]]*verification::run_stage \.\/gradlew .*\|\| rc=\$\?/ { g = NR }
  /^[[:space:]]*verification::require_stage_owner / { d = NR }
  /^[[:space:]]*gate_after_invocation .*> \/dev\/null 2>&1/ { a = NR }
  /^[[:space:]]*printf -v "\$out_var"/ { e = NR }
  END { print ((g && d && a && e && g < d && d < a && a < e) ? "wired" : "unwired") }')"
gc_check C18 wired "$wiring"

# Losing the stage owner must also stop a diagnostic or formatter run.
stage_failure=0
(
  source "$ROOT/scripts/lib/verification-lock.sh"
  workstation_stage() { return 125; }
  rc=0
  verification::run_stage true > "$d/stage.log" 2>&1 || rc=$?
  verification::require_stage_owner "$rc" "$d/stage.log"
  touch "$d/continued-after-owner-loss"
) 2> "$d/owner-loss.log" || stage_failure=$?
[[ $stage_failure == 125 && ! -e "$d/continued-after-owner-loss" ]] || fail 'advanced after losing the stage owner'

grep -qF "$d/stage.log" "$d/owner-loss.log" || fail 'ownership failure omitted the stage log from stderr'
(
  source "$ROOT/scripts/lib/verification-lock.sh"
  rc=0; verification::run_stage bash -c 'exit 125' || rc=$?
  verification::require_stage_owner "$rc" "$d/stage.log"
  [[ $rc == 125 ]]
) || fail 'portable stage status 125 lost its normal failure handling'

(
  source "$ROOT/scripts/lib/verification-lock.sh"
  verification::check_gradle_args -Fstrict -Flenient -Msha256 -- --continuous || exit 1
  for option in -qt -tq --daemon --foreground --continuous -Dorg.gradle.daemon=TRUE; do
    if verification::check_gradle_args "$option"; then exit 1; fi
  done
  for option in -P --project-prop; do
    if verification::check_gradle_args "$option" kotlin.compiler.execution.strategy=DAEMON; then exit 1; fi
  done
) 2> "$d/argument-validation.log" || fail 'Gradle foreground argument validation'

d="$(gc_case c19)"; gc_log "$d/step.log" 'java.nio.file.NoSuchFileException at FooTest.kt:42'
gc_xml "$(gc_res "$d")" error 'fixture file missing' 'java.nio.file.NoSuchFileException: /tmp/fixture.csv
	at co.x.FooTest.readsBody(FooTest.kt:42)'
gc_check C19 nocrash "$(gc_crashed "$d")"

d="$(gc_case c20)"; gc_log "$d/step.log" 'java.lang.OutOfMemoryError at FooTest.kt:42'
gc_xml "$(gc_res "$d")" error 'java.lang.OutOfMemoryError: Java heap space' 'boom'
gc_check C20 nocrash "$(gc_crashed "$d")"

d="$(gc_case c21)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$(gc_res "$d")" failure 'boom' "$EOF_TEXT"
gc_check C21 nocrash "$(gc_crashed "$d")"

d="$(gc_case c22)"; cp "$c2/step.log" "$d/step.log"
gc_xml "$(gc_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"; touch -r "$d/step.log.started" "$(gc_res "$d")"
gc_check C22 nocrash "$(gc_crashed "$d")"

d="$(gc_case c23)"; gc_log "$d/step.log" 'org.opentest4j.AssertionFailedError at FooTest.kt:42'
gc_check C23a nocrash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C23b nocrash "$(gc_crashed "$d")"

# ---- #1173: a known line that carries a weak token is not a crash signature ----
# gc_breach_log builds the shape of the kept gate logs that were misread (1165 d1/d3, gate-bbf916132):
# the script sandbox's retained-size thread prints its bounded-heap refusal at column 1 on stderr,
# far from the one assertion that failed. A "fresh" log has no <log>.crashclass beside it, asserted
# before the read: gate_crashed answers from a stored class without reading the log.
GC_KNOWN_LINE='Exception in thread "Sandbox [1] Retained Size Computation Thread-3" java.lang.OutOfMemoryError: Garbage-collected heap size exceeded. Consider increasing the maximum Java heap size, for example with '"'-Xmx'."
GC_HEAP_LINE='java.lang.OutOfMemoryError: Java heap space'
GC_WORKER_EXIT="Process 'Gradle Test Executor 7' finished with non-zero exit value 137"
GC_BREACH_MSG="case 'array-fill 1e9': expected:&lt;REFUSED&gt; but was:&lt;BOUNDED&gt;"
gc_breach_log() { # gc_breach_log <file> [<known-line>] [<extra-line>...] — the failing breach-suite log; extra lines follow the known line
  local f="$1" known="${2:-$GC_KNOWN_LINE}"; shift; [ $# -eq 0 ] || shift
  {
    printf '> Task :modules:scripting:breachSuite\n\n%s\n' "$known"
    [ $# -eq 0 ] || printf '%s\n' "$@"
    printf "\nJavaScriptBreachTest > every case's measured outcome and refusal match the prediction, and the report lands() FAILED\n"
    printf "    org.opentest4j.AssertionFailedError: case 'array-fill 1e9': measured BreachRow(case=array-fill 1e9, outcome=BOUNDED, evidence=ScriptTimeoutException at 10000 ms; thread ended inside the grace, secondsLived=10, heapDeltaMb=0)\n    expected:<REFUSED> but was:<BOUNDED>\n"
    printf '\n5 tests completed, 1 failed\n\n> Task :modules:scripting:breachSuite FAILED\n\nFAILURE: Build failed with an exception.\n\n'
    printf "* What went wrong:\nExecution failed for task ':modules:scripting:breachSuite'.\n> There were failing tests. See the report at: file:///x/modules/scripting/build/reports/tests/breachSuite/index.html\n\nBUILD FAILED in 21m 14s\n"
  } > "$f"
}
gc_breach_res() { echo "$1/modules/scripting/build/test-results/breachSuite/TEST-co.x.FooTest.xml"; }
gc_breach_xml() { gc_xml "$(gc_breach_res "$1")" failure "$GC_BREACH_MSG" 'org.opentest4j.AssertionFailedError'; }
gc_fresh() { # gc_fresh <case-dir> <case> [noxml] — fixture premises: no stored class; with noxml, no result file either
  [ ! -e "$1/step.log.crashclass" ] || fail "#132 $2: a stored class sits beside the log (fixture premise)"
  [ "${3:-}" != noxml ] || [ -z "$(find "$1" -name '*.xml' -print -quit)" ] || fail "#132 $2: a result file sits under the case (fixture premise)"
}
gc_stored() { local cls=none; [ ! -s "$1.crashclass" ] || IFS= read -r cls < "$1.crashclass" || :; echo "$cls"; }

d="$(gc_case c24)"; gc_breach_log "$d/step.log"; gc_breach_xml "$d"; gc_fresh "$d" C24
gc_check C24a nocrash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C24b nocrash "$(gc_crashed "$d")"
gate_after_invocation 1 "$d/step.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C24c reported "$(gc_stored "$d/step.log")"
c24="$d"

# C25 to C28: every other line that carries a crash word still counts.
d="$(gc_case c25)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_HEAP_LINE"; gc_breach_xml "$d"
gc_check C25a crash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C25b crash "$(gc_crashed "$d")"
d="$(gc_case c26)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_WORKER_EXIT"; gc_breach_xml "$d"
gc_check C26 crash "$(gc_crashed "$d")"
d="$(gc_case c27)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" 'Exception in thread "Test worker" java.lang.OutOfMemoryError: Garbage-collected heap size exceeded.'
gc_breach_xml "$d"
gc_check C27 crash "$(gc_crashed "$d")"
d="$(gc_case c28)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "    $GC_KNOWN_LINE"; gc_breach_xml "$d"
gc_check C28 crash "$(gc_crashed "$d")"

d="$(gc_case c29)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C29
gc_check C29 1 "$(gate_crash_ignored "$d/step.log")"

# C30: the read with only grep on the PATH (C10's directory), on fresh logs.
d="$(gc_case c30a)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C30a
gc_check C30a nocrash "$( (PATH="$nopy"; gc_rc gate_crashed "$d/step.log") )"
c30a="$d"
d="$(gc_case c30b)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_HEAP_LINE"; gc_fresh "$d" C30b
gc_check C30b crash "$( (PATH="$nopy"; gc_rc gate_crashed "$d/step.log") )"
c30b="$d"

# C31, C32: the word the summary shows comes from a counted line. C31b's other weak word sits AFTER
# the known line, so a helper that reads the raw log would show OutOfMemoryError.
gc_check C31a 'OutOfMemoryError:' "$(gate_crash_word "$c30b/step.log" || true)"
d="$(gc_case c31b)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" 'java.io.EOFException: unexpected end of stream'
gc_check C31b 'EOFException:' "$(gate_crash_word "$d/step.log" || true)"
gc_check C32 none "$(gate_crash_word "$c30a/step.log" || true; echo none)"

# C34: the entry is the whole line, and only digits stand for its two numbers.
d="$(gc_case c34a)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_KNOWN_LINE Gradle build daemon disappeared unexpectedly"; gc_breach_xml "$d"
gc_check C34a crash "$(gc_crashed "$d")"
d="$(gc_case c34b)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "${GC_KNOWN_LINE%% Consider increasing*}"; gc_breach_xml "$d"
grep -q 'exceeded\.$' "$d/step.log" || fail '#132 C34b: the known line was not cut after "exceeded." (fixture premise)'
gc_check C34b crash "$(gc_crashed "$d")"
gc_other="${GC_KNOWN_LINE/Sandbox \[1\]/Sandbox [12]}"; gc_other="${gc_other/Thread-3\"/Thread-407\"}"
d="$(gc_case c34c)"; gc_breach_log "$d/step.log" "$gc_other"; gc_breach_xml "$d"
grep -qF 'Sandbox [12] Retained Size Computation Thread-407"' "$d/step.log" || fail '#132 C34c: the numbers did not change (fixture premise)'
gc_check C34c nocrash "$(gc_crashed "$d")"
gc_other="${GC_KNOWN_LINE/Sandbox \[1\]/Sandbox [N]}"; gc_other="${gc_other/Thread-3\"/Thread-N\"}"
d="$(gc_case c34d)"; gc_breach_log "$d/step.log" "$gc_other"; gc_breach_xml "$d"
grep -qF 'Sandbox [N] Retained Size Computation Thread-N"' "$d/step.log" || fail '#132 C34d: the numbers did not become letters (fixture premise)'
gc_check C34d crash "$(gc_crashed "$d")"

# C35, C36: issue #1173's second acceptance point, no result file. The known line alone is no
# signature; any other OutOfMemoryError with no result file is a crash exactly as before.
d="$(gc_case c35)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C35 noxml
gc_check C35a nocrash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C35b nocrash "$(gc_crashed "$d")"
c35="$d"
d="$(gc_case c36)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_HEAP_LINE"; gc_fresh "$d" C36 noxml
gc_check C36a crash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C36b crash "$(gc_crashed "$d")"

# C37: the per-word read leaves the known line out too — a result file reports the EOFException,
# and the log's only OutOfMemoryError is the known line.
d="$(gc_case c37)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" '    java.io.EOFException at FooTest.kt:42'
gc_xml "$(gc_breach_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"; gc_fresh "$d" C37
gc_check C37 nocrash "$(gc_crashed "$d")"

# C38: fail-closed on the ignore scan. Its grep prints the match and then ends 2: nothing is left out.
gc_failing_ignore_scan() { # gc_failing_ignore_scan <command>... — runs it where the scan for the known line fails after printing
  ( grep() { local a; for a in "$@"; do case "$a" in *'Retained Size Computation Thread'*) command grep "$@"; return 2 ;; esac; done; command grep "$@"; }
    "$@" )
}
d="$(gc_case c38)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C38
gc_check C38a crash "$(gc_failing_ignore_scan gc_rc gate_crashed "$d/step.log")"
gc_check C38b 0 "$(gc_failing_ignore_scan gate_crash_ignored "$d/step.log")"
gc_check C38c nocrash "$(gc_rc gate_crashed "$d/step.log")"
gc_check C38d 1 "$(gate_crash_ignored "$d/step.log")"

# C40: fail-closed on the whole-log count. It ends 2 with no output (every other grep is real): the
# presence check of before answers, nothing is left out, and the summary follows that verdict.
gc_failing_whole_count() { # gc_failing_whole_count <command>... — runs it where a grep -c over a FILE fails
  ( grep() { if [ "${1:-}" = -c ] && [ -f "${!#}" ]; then return 2; fi; command grep "$@"; }
    "$@" )
}
d="$(gc_case c40)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_WORKER_EXIT"; gc_breach_xml "$d"; gc_fresh "$d" C40
gc_check C40a crash "$(gc_failing_whole_count gc_rc gate_crashed "$d/step.log")"
gc_check C40b crash "$(gc_failing_whole_count gc_crashed "$d")"
gc_fresh "$c35" C40c
gc_check C40c crash "$(gc_failing_whole_count gc_rc gate_crashed "$c35/step.log")"
gc_check C40d 'OutOfMemoryError:' "$(gc_failing_whole_count gate_crash_word "$c35/step.log" || true)"
gc_check C40e none "$(gate_crash_word "$c35/step.log" || true; echo none)"

# C33: the summary's note under a failed step — with its count; nothing without a known line;
# nothing when the read fell back to the raw log (C33a is C33c's control on the same log).
GC_NOTE1='left out of the crash read: 1 known line(s) — DEVELOPMENT.md §9.4'
gc_check C33a "$GC_NOTE1" "$(gate_crash_note "$c35/step.log")"
gc_check C33b none "$(gate_crash_note "$c2/step.log"; echo none)"
gc_check C33c none "$(gc_failing_whole_count gate_crash_note "$c35/step.log"; echo none)"

# C41: the summary follows the STORED verdict. The step is classified while the whole-log count
# fails (stored crash, because of the known line); the count works again when the summary reads
# the same log and sidecar. Controls: a stored `reported`, and a stored crash another line explains.
d="$(gc_case c41)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C41 noxml
gc_failing_whole_count gate_after_invocation 1 "$d/step.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C41a crash "$(gc_stored "$d/step.log")"
gc_check C41b 'OutOfMemoryError:' "$(gate_crash_word "$d/step.log" || true)"
gc_check C41c none "$(gate_crash_note "$d/step.log"; echo none)"
gc_check C41d "reported|$GC_NOTE1" "$(gc_stored "$c24/step.log")|$(gate_crash_note "$c24/step.log")"
d="$(gc_case c41e)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" "$GC_WORKER_EXIT"; gc_fresh "$d" C41e
gate_after_invocation 1 "$d/step.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C41e "crash|$GC_NOTE1" "$(gc_stored "$d/step.log")|$(gate_crash_note "$d/step.log")"

# C39: gate.sh shows the word and the note through the helpers, from places every failed step
# reaches — pinned by position in the source, C18's style. A call counts only as an active
# command line (its first word is the call, or the buildSrc pass guard), never inside a comment.
gs="$ROOT/scripts/gate.sh"
gc_check C39a 0:2 "$(grep -v -E '^[[:space:]]*#' "$gs" | grep -c -E 'NoSuchFileException|EOFException|OutOfMemoryError' || true):$(grep -c -E '^[[:space:]]*gate_crash_word "' "$gs" || true)"
gc_check C39b 1:1 "$(grep -c -E '^[[:space:]]*gate_crash_note "\$logf"' "$gs" || true):$(grep -B1 -F 'echo "        log: $logf"' "$gs" | grep -c -E '^[[:space:]]*gate_crash_note "\$logf"' || true)"
gc_bsrc_call='^[[:space:]]*\[ "\$bverdict" = pass \] \|\| gate_crash_note "\$LOGDIR/buildsrc-test\.log"'
gc_esac="$(awk '/^case "\$bverdict" in/ { c = 1; next } c && /^esac$/ { print NR; exit }' "$gs")"
gc_check C39c 1:1 "$(grep -c -E '^[[:space:]]*(\[ "\$bverdict" = pass \] \|\| )?gate_crash_note "\$LOGDIR/buildsrc-test\.log"' "$gs" || true):$(sed -n "$(( ${gc_esac:-0} + 1 ))p" "$gs" | grep -c -E "$gc_bsrc_call" || true)"

# ---- #1173 r2: one read per verdict, and the read recorded with the verdict ----
# C42: ANY one failed grep of the read that leaves the known lines out makes the WHOLE verdict the
# raw log's. gc_fault_at fails the k-th grep call once, three ways: `fail` ends 2 printing nothing,
# `late` prints the real answer and ends 2, `junk` prints a word that is not a number and ends 0
# (a count only; any other call ends 2). gc_greps counts the calls of an unfaulted run, so the
# sweep covers every one and cannot run empty.
gc_fault_at() { # gc_fault_at <k> <fail|late|junk> <command>... — the k-th grep call fails once, every other is real
  local k="$1" kind="$2" calls="$G/fault-calls"; shift 2; : > "$calls"
  ( grep() {
      printf x >> "$calls"
      if [ "$(wc -c < "$calls" | tr -d ' ')" -eq "$k" ]; then
        case "$kind" in
          late) command grep "$@"; return 2 ;;
          junk) if [ "${1:-}" = -c ]; then echo x; return 0; fi; return 2 ;;
          *) return 2 ;;
        esac
      fi
      command grep "$@"
    }
    "$@" )
}
gc_greps() { gc_fault_at 0 fail "$@" > /dev/null 2>&1 || true; wc -c < "$G/fault-calls" | tr -d ' '; }
gc_leftout() { local n=none; [ ! -s "$1.crashleftout" ] || IFS= read -r n < "$1.crashleftout" || :; echo "$n"; }
gc_store() { gate_after_invocation 1 "$1/step.log" "$1/modules" "$1/tests" "$1/buildSrc" || true; }
gc_summary() { echo "$(gc_stored "$1")|$(gc_leftout "$1")|$(gate_crash_word "$1" || true)|$(gate_crash_note "$1")"; }

d="$(gc_case c42)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C42 noxml
gc_k="$(gc_greps gc_crashed "$d")"
[ "$gc_k" -ge 3 ] || fail "#132 C42: the read made only $gc_k grep calls — the sweep would prove nothing (fixture premise)"
gc_check C42a nocrash "$(gc_crashed "$d")"
gc_bad=''; gc_n=0
for gc_kind in fail late junk; do
  for gc_i in $(seq 1 "$gc_k"); do
    gc_n=$((gc_n + 1))
    [ "$(gc_fault_at "$gc_i" "$gc_kind" gc_crashed "$d")" = crash ] || gc_bad="$gc_bad $gc_kind@$gc_i"
  done
done
gc_check C42b "$((3 * gc_k)) of $((3 * gc_k)) crash" "$((gc_n - $(printf '%s\n' $gc_bad | grep -c . || true))) of $gc_n crash${gc_bad:+ — not:$gc_bad}"
gc_check C42c nocrash "$(gc_fault_at "$((gc_k + 1))" fail gc_crashed "$d")"
# C42d: the same sweep through the stored verdict — class, number, word and note, read with the real grep afterwards.
gc_bad=''; gc_n=0
for gc_kind in fail late junk; do
  for gc_i in $(seq 1 "$gc_k"); do
    gc_n=$((gc_n + 1))
    gc_fault_at "$gc_i" "$gc_kind" gc_store "$d"
    [ "$(gc_summary "$d/step.log")" = 'crash|0|OutOfMemoryError:|' ] || gc_bad="$gc_bad $gc_kind@$gc_i"
  done
done
gc_check C42d "$((3 * gc_k)) of $((3 * gc_k)) stored crash, 0 left out, the raw word, no note" "$((gc_n - $(printf '%s\n' $gc_bad | grep -c . || true))) of $gc_n stored crash, 0 left out, the raw word, no note${gc_bad:+ — not:$gc_bad}"
gc_store "$d"
gc_check C42e "reported|1||$GC_NOTE1" "$(gc_summary "$d/step.log")"
# C42f: a raw-log verdict still lets a result file explain a word — one failed grep is no blanket crash.
gc_check C42f nocrash "$(gc_fault_at 1 fail gc_crashed "$c2")"

# C43: a count over the ignored lines that fails, or answers something that is not a number: the
# verdict is the raw log's, and the word and the note follow it under the same fault.
gc_failing_ignored_count() { # gc_failing_ignored_count <fail|junk> <command>... — every grep -c with no file to read fails
  local kind="$1"; shift
  ( grep() { if [ "${1:-}" = -c ] && [ ! -f "${!#}" ]; then [ "$kind" = junk ] || return 2; echo x; return 0; fi; command grep "$@"; }
    "$@" )
}
d="$(gc_case c43)"; gc_breach_log "$d/step.log"; gc_fresh "$d" C43 noxml
for gc_kind in fail junk; do
  gc_check "C43${gc_kind:0:1}" 'crash|OutOfMemoryError:|none' "$(gc_failing_ignored_count "$gc_kind" gc_crashed "$d")|$(gc_failing_ignored_count "$gc_kind" gate_crash_word "$d/step.log" || true)|$(gc_failing_ignored_count "$gc_kind" gate_crash_note "$d/step.log"; echo none)"
done

# C44: the stored verdict carries its own read. The known line, then an EOFException a fresh result
# file reports: `reported` on the normal read; `crash` when the whole-log count failed at that
# moment (the raw log's OutOfMemoryError is reported by nobody). The summary reads the record —
# not the log's remaining signature, not the result files of a later invocation.
d="$(gc_case c44)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" '    java.io.EOFException: unexpected end of stream'
gc_xml "$(gc_breach_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"; gc_fresh "$d" C44
gc_store "$d"
gc_check C44a "reported|1|EOFException:|$GC_NOTE1" "$(gc_summary "$d/step.log")"
gc_failing_whole_count gc_store "$d"
gc_check C44b 'crash|0|OutOfMemoryError:|' "$(gc_summary "$d/step.log")"
gc_check C44c crash "$(gc_crashed "$d")"
rm -f "$(gc_breach_res "$d")"; gc_breach_xml "$d"
gc_check C44d 'crash|0|OutOfMemoryError:|' "$(gc_summary "$d/step.log")"
gc_xml "$(gc_breach_res "$d")" failure "$EOF_MSG" "$EOF_TEXT"; gc_store "$d"
gc_check C44e "reported|1|EOFException:|$GC_NOTE1" "$(gc_summary "$d/step.log")"
gate_after_invocation 0 "$d/step.log" "$d/modules" "$d/tests" "$d/buildSrc" || true
gc_check C44f 'none|none' "$(gc_stored "$d/step.log")|$(gc_leftout "$d/step.log")"

# C45: a record written before this number existed — a class and nothing else — left nothing out,
# and so does a number that is not one. A number with no class beside it is read by nobody.
d="$(gc_case c45)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" '    java.io.EOFException: unexpected end of stream'; gc_fresh "$d" C45 noxml
echo crash > "$d/step.log.crashclass"
gc_check C45a 'crash|crash|none|OutOfMemoryError:|' "$(gc_rc gate_crashed "$d/step.log")|$(gc_summary "$d/step.log")"
echo reported > "$d/step.log.crashclass"
gc_check C45b 'nocrash|reported|none|OutOfMemoryError:|' "$(gc_rc gate_crashed "$d/step.log")|$(gc_summary "$d/step.log")"
echo crash > "$d/step.log.crashclass"
gc_bad=''
for gc_num in x -1 '1 2' 1x ''; do
  printf '%s\n' "$gc_num" > "$d/step.log.crashleftout"
  [ "$(gate_crash_word "$d/step.log" || true)|$(gate_crash_note "$d/step.log")" = 'OutOfMemoryError:|' ] || gc_bad="$gc_bad [$gc_num]"
done
gc_check C45c 'none wrong' "none wrong${gc_bad:+ — wrong:$gc_bad}"
echo 1 > "$d/step.log.crashleftout"
gc_check C45d "EOFException:|$GC_NOTE1" "$(gate_crash_word "$d/step.log" || true)|$(gate_crash_note "$d/step.log")"
rm -f "$d/step.log.crashclass"; echo 0 > "$d/step.log.crashleftout"
gc_check C45e "EOFException:|$GC_NOTE1" "$(gate_crash_word "$d/step.log" || true)|$(gate_crash_note "$d/step.log")"

# C46: under a stored verdict the note needs no read of the log, and the word never comes from a
# line that verdict left out — also when the other lines cannot be read now.
d="$(gc_case c46)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" '    java.io.EOFException: unexpected end of stream'; gc_fresh "$d" C46 noxml
gc_store "$d"
gc_check C46a "crash|1|EOFException:|$GC_NOTE1" "$(gc_summary "$d/step.log")"
gc_no_grep() { ( grep() { return 2; }; "$@" ); }
gc_no_grep_v() { ( grep() { [ "${1:-}" != -v ] || return 2; command grep "$@"; }; "$@" ); }
gc_check C46b "$GC_NOTE1" "$(gc_no_grep gate_crash_note "$d/step.log")"
gc_check C46c none "$(gc_no_grep_v gate_crash_word "$d/step.log" || true; echo none)"

# C47: a read that contradicts itself is no read — the whole-log count answers 0 while the known
# line carries the word. Never a count below zero, never "no signature" from it.
gc_lying_whole_count() { ( grep() { if [ "${1:-}" = -c ] && [ -f "${!#}" ]; then echo 0; return 1; fi; command grep "$@"; }; "$@" ); }
gc_check C47 'crash|none' "$(gc_lying_whole_count gc_rc gate_crashed "$c35/step.log")|$(gc_lying_whole_count gate_crash_note "$c35/step.log"; echo none)"

# C48: the buildSrc stage's "the log carries a signature" read falls back to the raw log as well —
# a word a test reported, offline, with the count failing: `fail`, never the fail-soft skip.
d="$(gc_case c48)"; gc_log "$d/step.log" 'Could not GET resource' 'java.io.EOFException'
gc_xml "$d/buildSrc/build/test-results/test/TEST-co.x.FooTest.xml" failure "$GET_MSG" "$GET_MSG"
gc_check C48 'fail|fail' "$(gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" offline)|$(gc_failing_whole_count gate_classify_buildsrc 1 "$d/step.log" "$d/buildSrc/build/test-results/test" offline)"

# C49: a directory at either record path blocks storage. It stays empty, and the summary
# and classification read the log because there is no stored pair.
d="$(gc_case c49a)"; gc_breach_log "$d/step.log" "$GC_KNOWN_LINE" 'java.io.EOFException: unexpected end of stream'
mkdir "$d/step.log.crashleftout"
gc_store "$d"
gc_check C49a "|EOFException:|$GC_NOTE1" "$(find "$d" -type f -name '*crashclass*' -print)|$(gate_crash_word "$d/step.log")|$(gate_crash_note "$d/step.log")"
d="$(gc_case c49b)"; gc_breach_log "$d/step.log"
mkdir "$d/step.log.crashclass"
gc_store "$d"
gc_check C49b 'nocrash|' "$(gc_rc gate_crashed "$d/step.log")|$(find "$d" -type f -name '*crash*' -print)"

gc_ran="$(printf '%s\n' $gc_ids | sort -u | wc -l | tr -d ' ')"
[ "$gc_red" -eq 0 ] || fail "#132: $gc_red case(s) RED"
[ "$gc_ran" -ge 49 ] || fail "#132: only $gc_ran of 49 cases ran"
ok "#132: $gc_ran cases — a crash word a fresh failed JUnit XML carries is a test failure; a known line is no signature; anything else stays a crash"
echo '  crash-report self-test: PASS'

# ---- #974: gate_e2e_fork_args: the exclusive gate's own integration fork count --------------
# Caller args pinning dp.test.forks.e2e win first; an empty GATE_E2E_FORKS means the
# default 4 silently; garbage or <1 falls back to it with ONE stderr line; MemAvailable
# below the floor (or unreadable) appends nothing and the header says why; otherwise
# -Pdp.test.forks.e2e=<forks> is printed with the decision in the header. Every branch
# returns 0. Every case runs; the block fails at its end on any RED or when fewer than
# 13 cases ran.
fe_ids=''; fe_red=0
fe_check() { # fe_check <case> <expected> <actual>
  fe_ids="$fe_ids ${1%%[a-z]}"
  if [ "$2" = "$3" ]; then ok "#974 $1: $2"; else echo "  RED  #974 $1: expected $2, got $3" >&2; fe_red=$((fe_red + 1)); fi
}
fe_run() { # fe_run <mem> <floor> <raw> [caller args...] — sets $fe_out, keeps stderr in $fe_err
  # Both via files: this helper runs in the caller's shell — capturing stdout through a
  # command substitution would run gate_e2e_fork_args in a SUBSHELL and lose $fe_err.
  fe_err="$T/fe-stderr"
  gate_e2e_fork_args "$@" 2> "$fe_err" > "$T/fe-stdout"
  fe_out="$(cat "$T/fe-stdout")"
}
fe_header() { cat "$fe_err"; }

fe_run 24083 36864 ''
fe_check F1a no-arg "$([ -z "$fe_out" ] && echo no-arg)"
fe_check F1b ' integration forks: repository default (MemAvailable 24 GB below floor 36 GB)' "$(fe_header)"

fe_run 40000 36864 ''
fe_check F2a '-Pdp.test.forks.e2e=4' "$fe_out"
fe_check F2b ' integration forks: 4 (MemAvailable 40 GB, floor 36 GB)' "$(fe_header)"

fe_run 40000 36864 6
fe_check F2c '-Pdp.test.forks.e2e=6' "$fe_out"
fe_check F2d ' integration forks: 6 (MemAvailable 40 GB, floor 36 GB)' "$(fe_header)"

fe_run 24083 36864 '' '-Pdp.test.forks.e2e=2'
fe_check F3a no-arg "$([ -z "$fe_out" ] && echo no-arg)"
fe_check F3b ' integration forks: caller-set (GATE_GRADLE_ARGS pins dp.test.forks.e2e)' "$(fe_header)"
fe_run 40000 36864 '' '--max-workers=12' '-Pdp.test.forks.e2e=8'
fe_check F3c no-arg "$([ -z "$fe_out" ] && echo no-arg)"
fe_check F3d ' integration forks: caller-set (GATE_GRADLE_ARGS pins dp.test.forks.e2e)' "$(fe_header)"

fe_run 40000 36864 'abc'
fe_check F4a '-Pdp.test.forks.e2e=4' "$fe_out"
# TWO stderr lines: the ONE fallback warning + the always-on decision header (D5).
fe_check F4b 2 "$(wc -l < "$fe_err")"
fe_check F4c 1 "$(grep -c 'is not an integer of at least 1' "$fe_err")"
fe_run 40000 36864 0
fe_check F4d '-Pdp.test.forks.e2e=4' "$fe_out"
fe_check F4e 1 "$(grep -c 'is not an integer of at least 1' "$fe_err")"

fe_run 24083 36864 ''
fe_check F4f 0 "$(grep -c 'is not an integer of at least 1' "$fe_err")"

fe_run '' 36864 ''
fe_check F5a no-arg "$([ -z "$fe_out" ] && echo no-arg)"
fe_check F5b ' integration forks: repository default (MemAvailable unreadable, floor 36 GB)' "$(fe_header)"

fe_check F6a 24576 "$(GATE_E2E_MEM_FLOOR_MB=abc gate_e2e_mem_floor_mb 2>/dev/null)"
GATE_E2E_MEM_FLOOR_MB=abc gate_e2e_mem_floor_mb 2> "$fe_err" > /dev/null
fe_check F6b 1 "$(wc -l < "$fe_err")"
fe_check F6c 5000 "$(GATE_E2E_MEM_FLOOR_MB=5000 gate_e2e_mem_floor_mb 2>/dev/null)"

fe_check F7a 24 "$(gate_e2e_gb 24083)"
fe_check F7b 36 "$(gate_e2e_gb 36864)"
fe_check F7c 1 "$(gate_e2e_gb 1023)"
fe_check F7d 0 "$(gate_e2e_gb 0)"

# The wiring itself: gate.sh reads MemAvailable, calls the function (since #1165 through
# gate_parallel_args, which calls gate_e2e_fork_args), and appends the result into
# GATE_EXTRA_ARGS — in that order, AFTER the lib is sourced, so the cycles' run() calls
# below read the array with the fork argument in it (C18-style source check).
wiring="$(awk '
  /lib\/gate-stages\.sh/ && /^source/ { s = NR }
  /MemAvailable:/ { r = NR }
  /gate_parallel_args "\$mem_avail"/ { c = NR }
  /GATE_EXTRA_ARGS\+=/ { a = NR }
  END { print ((s && r && c && a && s < r && r < c && c < a) ? "wired" : "unwired") }' "$ROOT/scripts/gate.sh")"
fe_check W1 wired "$wiring"

fe_ran="$(printf '%s\n' $fe_ids | sort -u | wc -l | tr -d ' ')"
[ "$fe_red" -eq 0 ] || fail "#974: $fe_red case(s) RED"
[ "$fe_ran" -ge 8 ] || fail "#974: only $fe_ran of 8 cases ran"
ok "#974: $fe_ran cases — caller wins first, garbage forks falls back once, a short machine falls back loudly, memory admits four forks"

# ---- #1165: gate_parallel_args: the wide tier of the exclusive gate ---------------------
# At or above the LARGER of the two floors the gate gives the integration suite eight
# forks and also appends -Pdp.test.forks= and --max-workers=; below it #974's behaviour
# stands unchanged. Each caller-set value suppresses only the argument it names. Two
# header lines, always. Every branch returns 0. Every case runs; the block fails at its
# end on any RED or when fewer than 22 cases ran.
we_ids=''; we_red=0
we_check() { # we_check <case> <expected> <actual>
  we_ids="$we_ids $1"
  if [ "$2" = "$3" ]; then ok "#1165 $1: ${2//$'\n'/ / }"; else echo "  RED  #1165 $1: expected ${2//$'\n'/ / }, got ${3//$'\n'/ / }" >&2; we_red=$((we_red + 1)); fi
}
we_case() { # we_case <case> <expected args, space-joined> <expected stderr> <mem> <floor> <wide floor> <raw forks> [caller args...]
  local id="$1" want_args="$2" want_err="$3" rc; shift 3
  gate_parallel_args "$@" 2> "$T/we-stderr" > "$T/we-stdout"; rc=$?
  we_check "$id" "rc=0 args=[$want_args]"$'\n'"$want_err" \
    "rc=$rc args=[$(tr '\n' ' ' < "$T/we-stdout" | sed 's/ $//')]"$'\n'"$(cat "$T/we-stderr")"
}
we_all='-Pdp.test.forks.e2e=8 -Pdp.test.forks=6 --max-workers=12'
we_wide_e2e=' integration forks: 8 (MemAvailable 104 GB, floor 45 GB)'
we_wide_mod=' module forks: 6, workers: 12 (MemAvailable 104 GB, floor 45 GB)'
we_pinned_e2e=' integration forks: caller-set (GATE_GRADLE_ARGS pins dp.test.forks.e2e)'

we_case T1 "$we_all" "$we_wide_e2e"$'\n'"$we_wide_mod" 106000 24576 46080 ''
we_case T2 "$we_all" ' integration forks: 8 (MemAvailable 45 GB, floor 45 GB)'$'\n'' module forks: 6, workers: 12 (MemAvailable 45 GB, floor 45 GB)' 46080 24576 46080 ''
we_case T3 '-Pdp.test.forks.e2e=4' ' integration forks: 4 (MemAvailable 45 GB, floor 24 GB)'$'\n'' module forks and workers: repository default (MemAvailable 45 GB below floor 45 GB)' 46079 24576 46080 ''
we_case T4 '-Pdp.test.forks.e2e=4' ' integration forks: 4 (MemAvailable 24 GB, floor 24 GB)'$'\n'' module forks and workers: repository default (MemAvailable 24 GB below floor 45 GB)' 24576 24576 46080 ''
we_case T5 '' ' integration forks: repository default (MemAvailable 24 GB below floor 24 GB)'$'\n'' module forks and workers: repository default (MemAvailable 24 GB below floor 45 GB)' 24575 24576 46080 ''
we_case T6 '' ' integration forks: repository default (MemAvailable unreadable, floor 24 GB)'$'\n'' module forks and workers: repository default (MemAvailable unreadable, floor 45 GB)' '' 24576 46080 ''
# GATE_E2E_FORKS keeps its meaning on a wide machine: the caller's count against the
# four-fork floor; garbage steps DOWN to 4 with the one existing stderr line.
we_case T7 '-Pdp.test.forks.e2e=4 -Pdp.test.forks=6 --max-workers=12' ' integration forks: 4 (MemAvailable 104 GB, floor 24 GB)'$'\n'"$we_wide_mod" 106000 24576 46080 4
we_case T8 '-Pdp.test.forks.e2e=4 -Pdp.test.forks=6 --max-workers=12' "gate: GATE_E2E_FORKS='abc' is not an integer of at least 1; using the default 4"$'\n'' integration forks: 4 (MemAvailable 104 GB, floor 24 GB)'$'\n'"$we_wide_mod" 106000 24576 46080 abc
# The caller wins one argument at a time.
we_case T9 '-Pdp.test.forks=6 --max-workers=12' "$we_pinned_e2e"$'\n'"$we_wide_mod" 106000 24576 46080 '' -Pdp.test.forks.e2e=3
we_case T10 '-Pdp.test.forks.e2e=8 --max-workers=12' "$we_wide_e2e"$'\n'' module forks: caller-set, workers: 12 (MemAvailable 104 GB, floor 45 GB)' 106000 24576 46080 '' -Pdp.test.forks=2
we_case T11 '-Pdp.test.forks.e2e=8 -Pdp.test.forks=6' "$we_wide_e2e"$'\n'' module forks: 6, workers: caller-set (MemAvailable 104 GB, floor 45 GB)' 106000 24576 46080 '' --max-workers=4
we_case T12 '-Pdp.test.forks.e2e=8 -Pdp.test.forks=6' "$we_wide_e2e"$'\n'' module forks: 6, workers: caller-set (MemAvailable 104 GB, floor 45 GB)' 106000 24576 46080 '' --max-workers 4
we_case T13 '' "$we_pinned_e2e"$'\n'' module forks: caller-set, workers: caller-set (MemAvailable 104 GB, floor 45 GB)' 106000 24576 46080 '' -Pdp.test.forks=6 -Pdp.test.forks.e2e=4 --max-workers=12
# A four-fork floor set ABOVE the wide floor governs both tiers.
we_case T14 '' ' integration forks: repository default (MemAvailable 49 GB below floor 59 GB)'$'\n'' module forks and workers: repository default (MemAvailable 49 GB below floor 59 GB)' 50000 60000 46080 ''
we_case T15 "$we_all" ' integration forks: 8 (MemAvailable 60 GB, floor 59 GB)'$'\n'' module forks: 6, workers: 12 (MemAvailable 60 GB, floor 59 GB)' 61000 60000 46080 ''
we_case T16 '' "$we_pinned_e2e"$'\n'' module forks and workers: repository default (MemAvailable 30 GB below floor 45 GB)' 30000 24576 46080 '' -Pdp.test.forks.e2e=3

# The wide floor's reader: the default, an override, and text that must never reach
# arithmetic (bash evaluates a command substitution inside $(( ))).
we_check T17 46080 "$(unset GATE_WIDE_MEM_FLOOR_MB; gate_wide_mem_floor_mb 2>/dev/null)"
we_check T18 5000 "$(GATE_WIDE_MEM_FLOOR_MB=5000 gate_wide_mem_floor_mb 2>/dev/null)"
GATE_WIDE_MEM_FLOOR_MB='a[$(id)]' gate_wide_mem_floor_mb > "$T/we-stdout" 2> "$T/we-stderr"
we_check T19 '46080 stderr-lines=1 uid=0' "$(cat "$T/we-stdout") stderr-lines=$(wc -l < "$T/we-stderr" | tr -d ' ') uid=$(cat "$T/we-stdout" "$T/we-stderr" | grep -c 'uid=')"

# The call site: gate.sh's OWN lines, from the mapfile to the loop's end, run here with
# MemAvailable given. Each printed argument must become its own element — a command
# substitution appended whole would be ONE element holding newlines.
we_block="$(sed -n '/^mapfile -t parallel_args < <(gate_parallel_args /,/^done$/p' "$ROOT/scripts/gate.sh")"
we_elements() { # we_elements [caller args...] → the element count of GATE_EXTRA_ARGS after gate.sh's block
  (
    unset GATE_E2E_FORKS GATE_E2E_MEM_FLOOR_MB GATE_WIDE_MEM_FLOOR_MB
    GATE_EXTRA_ARGS=("$@"); mem_avail=106000
    [ -n "$we_block" ] || { echo no-block; exit 0; }
    eval "$we_block" 2>/dev/null
    printf '%s' "${#GATE_EXTRA_ARGS[@]}"
  )
}
we_check E1 3 "$(we_elements)"
we_check E2 3 "$(we_elements --max-workers=4)"

# The documented floor is the constant: a whole number of GB, stated exactly once.
we_check D1 'gb-multiple=yes stated=1' "gb-multiple=$([ "$((GATE_WIDE_MEM_FLOOR_DEFAULT_MB % 1024))" -eq 0 ] && echo yes || echo no) stated=$(grep -c "default ${GATE_WIDE_MEM_FLOOR_DEFAULT_MB} MB" "$ROOT/DEVELOPMENT.md")"

we_ran="$(printf '%s\n' $we_ids | sort -u | wc -l | tr -d ' ')"
[ "$we_red" -eq 0 ] || fail "#1165: $we_red case(s) RED"
[ "$we_ran" -ge 22 ] || fail "#1165: only $we_ran of 22 cases ran"
ok "#1165: $we_ran cases — the wide tier at its floor, #974 unchanged below it, the caller wins one argument at a time, one element per argument"
echo '  fork-decision self-test: PASS'

# #669: browser reports are rooted at build/, gate reports at modules/.
# Both artifact layouts work; repository buildSrc and nested snapshots stay separate.
recount_gate="$T/recount-gate"
recount_modules="$T/recount-modules"
recount_browser="$T/recount-browser"
mkdir -p "$recount_gate/modules/web/build/test-results/test" "$recount_browser/test-results/test" \
  "$recount_gate/buildSrc/build/test-results/test" "$recount_modules/web/build/test-results/test" \
  "$recount_modules/saved/worktree/build/test-results/test"
echo '<testsuite name="WebTest" tests="2" failures="0" errors="0" skipped="0"/>' > "$recount_gate/modules/web/build/test-results/test/TEST-WebTest.xml"
echo '<testsuite name="BrowserTest" tests="3" failures="0" errors="0" skipped="0"/>' > "$recount_browser/test-results/test/TEST-BrowserTest.xml"
echo '<testsuite name="GuardTest" tests="99" failures="0" errors="0" skipped="0"/>' > "$recount_gate/buildSrc/build/test-results/test/TEST-GuardTest.xml"
echo '<testsuite name="SavedTest" tests="99" failures="0" errors="0" skipped="0"/>' > "$recount_modules/saved/worktree/build/test-results/test/TEST-SavedTest.xml"
cp "$recount_gate/modules/web/build/test-results/test/TEST-WebTest.xml" "$recount_modules/web/build/test-results/test/TEST-WebTest.xml"
recount_sum="$(bash "$ROOT/scripts/test-recount.sh" "$recount_gate" "$recount_browser")" || fail '#669: browser artifact layout was not recounted'
[ "$recount_sum" = 'files=2 tests=5 failures=0 errors=0 skipped=0 unreadable=0' ] || fail '#669: artifact recount lost or duplicated a result'
recount_module_sum="$(bash "$ROOT/scripts/test-recount.sh" "$recount_modules" "$recount_browser")" || fail '#669: gate artifact layout was not recounted'
[ "$recount_module_sum" = "$recount_sum" ] || fail '#669: module artifact recount includes a saved tree or loses a module'
cp "$recount_gate/modules/web/build/test-results/test/TEST-WebTest.xml" "$recount_browser/test-results/test/TEST-WebTest.xml"
recount_rc=0
bash "$ROOT/scripts/test-recount.sh" "$recount_modules" "$recount_browser" > "$T/recount-out" 2> "$T/recount-err" || recount_rc=$?
[ "$recount_rc" -eq 4 ] && [ ! -s "$T/recount-out" ] && grep -q 'TEST-WebTest.xml' "$T/recount-err" || fail '#669: overlapping artifact roots were accepted'
ok '#669: both artifact roots recounted, buildSrc and saved trees excluded, cross-artifact duplicate refused'

# #983: every temp-hygiene summary line this test captured names a fixture base.
hygiene_lines="$(pgres::_check_hygiene_bases "$T")" || fail "#983: $hygiene_lines"
ok "#983: $hygiene_lines temp-hygiene summary line(s) captured, every one names a fixture base"

# #1147: the lint-first modes, --lint-only and --lint-fix, each case in a fixture of its own. The
# stand-in's lint modes (pgres::_write_standin): a format call rewrites `// unformatted`; the check
# prints findings in lint-print-1/2/3 and fmt-82-red; fmt-82 and fmt-82-red make the formatter exit 82.
LINT_MODES=(--lint-only --lint-fix)
LINT_AUTH=modules/auth/src/main/kotlin/co/x/Auth.kt
lint_argv_n() { if [ -f "$1/pregate-argv.log" ]; then wc -l < "$1/pregate-argv.log"; else echo 0; fi; }
lint_last() { tail -n 1 "$1/.pregate-logs/lint-only-verdict.log"; }
lint_hash() { sha256sum < "$1"; }
lint_evidence() { (cd "$1" && find .pregate-logs pregate-argv.log -type f -exec cksum {} + | LC_ALL=C sort); }
lint_planned() { # fixture → stage 1's planned arguments, as the stand-in records them (no ./gradlew)
  local line
  line="$(cd "$1" && bash scripts/pregate.sh --plan HEAD | sed -n 's/^stage=1 command=//p')"
  line="${line#./gradlew }"; printf '%s' "${line% }"
}
lint_fix_of() { [ "$1" = --lint-only ] && echo 0 || echo 1; }

# T1 [M]: after a full run, a green lint run leaves the lane's evidence byte-identical and runs
# exactly stage 1's planned command (after one format call under --lint-fix).
for M in "${LINT_MODES[@]}"; do
  X="$T/lint-t1$M"; pgres::_fixture "$X"
  run_fixture "$X" || fail "T1 [$M]: the full fixture run failed: $(tail -3 "$X/pregate.out")"
  grep -q '^PRE-GATE PASS ' "$X/.pregate-logs/0-verdict.log" || fail "T1 [$M]: the full run left no PASS verdict"
  cp "$X/.pregate-logs/0-verdict.log" "$T/lint-t1-verdict"; cp "$X/.pregate-logs/1-lint.log" "$T/lint-t1-lint"
  runs_before="$(cd "$X" && find .pregate-logs/runs -type f -exec cksum {} + | LC_ALL=C sort)"
  planned="$(lint_planned "$X")"; n0="$(lint_argv_n "$X")"
  rc=0; run_fixture "$X" "$M" || rc=$?
  [ "$rc" -eq 0 ] || fail "T1 [$M]: exit $rc: $(tail -5 "$X/pregate.out")"
  cmp -s "$T/lint-t1-verdict" "$X/.pregate-logs/0-verdict.log" || fail "T1 [$M]: 0-verdict.log changed"
  cmp -s "$T/lint-t1-lint" "$X/.pregate-logs/1-lint.log" || fail "T1 [$M]: 1-lint.log changed"
  [ "$runs_before" = "$(cd "$X" && find .pregate-logs/runs -type f -exec cksum {} + | LC_ALL=C sort)" ] || fail "T1 [$M]: .pregate-logs/runs changed"
  lint_last "$X" | grep -qE "^LINT-ONLY PASS .* lint=0 fix=$(lint_fix_of "$M") formatted=0 " || fail "T1 [$M]: verdict line: $(lint_last "$X")"
  calls=$(( $(lint_argv_n "$X") - n0 ))
  [ "$calls" -eq "$(( 1 + $(lint_fix_of "$M") ))" ] || fail "T1 [$M]: $calls Gradle calls"
  [ "$(tail -n 1 "$X/pregate-argv.log")" = "$planned" ] || fail "T1 [$M]: the check is not stage 1's planned command: $(tail -n 1 "$X/pregate-argv.log")"
  if [ "$M" = --lint-fix ]; then
    tail -n 2 "$X/pregate-argv.log" | head -n 1 | grep -q ':ktlintFormat ' || fail "T1 [$M]: the first call is not the format call"
  fi
  ok "#1147 T1 [$M]: green; 0-verdict.log, 1-lint.log and the run directories unchanged; stage 1's planned command, once"
done

# T2 [M]: a red check in a fixture with no earlier run: no lane verdict, the findings folded and relative.
for M in "${LINT_MODES[@]}"; do
  X="$T/lint-t2$M"; pgres::_fixture "$X" lint-print-1
  planned="$(lint_planned "$X")"
  rc=0; run_fixture "$X" "$M" || rc=$?
  [ "$rc" -eq 1 ] || fail "T2 [$M]: exit $rc"
  [ ! -e "$X/.pregate-logs/0-verdict.log" ] || fail "T2 [$M]: 0-verdict.log exists"
  lint_last "$X" | grep -qE '^LINT-ONLY FAIL .* lint=81 ' || fail "T2 [$M]: verdict line: $(lint_last "$X")"
  grep -qxF 'findings (2):' "$X/pregate.out" || fail "T2 [$M]: $(grep '^findings' "$X/pregate.out")"
  grep -qxF "  $LINT_AUTH:3:1: Line too long [MaxLineLength]" "$X/pregate.out" || fail "T2 [$M]: the detekt-shaped finding"
  grep -qxF '  modules/scripting/src/main/kotlin/co/x/Script.kt:2:5 Unexpected indentation (4) (should be 0)' "$X/pregate.out" \
    || fail "T2 [$M]: the ktlint-shaped finding"
  grep -qxF "full log: $X/.pregate-logs/lint-only.log" "$X/pregate.out" || fail "T2 [$M]: the log's path"
  [ "$(tail -n 1 "$X/pregate-argv.log")" = "$planned" ] || fail "T2 [$M]: a call after the stage-1 call"
  ok "#1147 T2 [$M]: red; no 0-verdict.log; findings (2) with relative paths, then the log's path; nothing after stage 1"
done

# T3: refused combinations, a second base, an unknown or hostile ref: exit 2, usage on stderr, no mutation.
X3="$T/lint-t3"; pgres::_fixture "$X3"; git -C "$X3" branch -M main
t3_sets=0
t3_case() {
  local rc=0
  (cd "$X3" && XDG_CACHE_HOME="$X3/.fixture-cache" bash scripts/pregate.sh "$@" > "$T/lint-t3.out" 2> "$T/lint-t3.err") || rc=$?
  [ "$rc" -eq 2 ] || fail "T3: exit $rc for [$*]"
  grep -q '^Usage: pregate.sh ' "$T/lint-t3.err" || fail "T3: no usage text on stderr for [$*]"
  t3_sets=$((t3_sets + 1))
}
for M in "${LINT_MODES[@]}"; do
  t3_case "$M" --plan; t3_case "$M" --continue-on-failure; t3_case "$M" --self-test; t3_case "$M" HEAD HEAD
  t3_case "$M" nonexistent-ref-1147; t3_case "$M" -- -x; t3_case "$M" 'a b;c'
done
t3_case --lint-only --lint-fix; t3_case --lint-fix --lint-only
[ ! -e "$X3/.pregate-logs" ] && [ ! -e "$X3/.fixture-cache" ] && [ ! -e "$X3/pregate-argv.log" ] || fail 'T3: a refused run left state behind'
[ "$t3_sets" -eq 16 ] || fail "T3: $t3_sets argument sets"
ok "#1147 T3: $t3_sets refused argument sets exit 2 with the usage text on stderr and leave nothing behind"

# T4 [M]: the lock is held for the fixture's checkout: exit 75, nothing written, no Gradle call.
for M in "${LINT_MODES[@]}"; do
  X="$T/lint-t4$M"; pgres::_fixture "$X"
  run_fixture "$X" || fail "T4 [$M]: the full fixture run failed"
  printf '// unformatted\n' >> "$X/$LINT_AUTH"
  (
    export XDG_CACHE_HOME="$X/.fixture-cache"
    verification::lock fixture-1147 "$X" || fail "T4 [$M]: holder"
    before="$(lint_evidence "$X")"; n0="$(lint_argv_n "$X")"; h0="$(lint_hash "$X/$LINT_AUTH")"
    rc=0; (cd "$X" && bash scripts/pregate.sh "$M" HEAD 9>&- 10>&- 11>&- > "$T/lint-t4.out" 2>&1) || rc=$?
    [ "$rc" -eq 75 ] || fail "T4 [$M]: exit $rc while the lock is held: $(tail -3 "$T/lint-t4.out")"
    [ "$before" = "$(lint_evidence "$X")" ] || fail "T4 [$M]: evidence changed"
    [ "$n0" = "$(lint_argv_n "$X")" ] || fail "T4 [$M]: a Gradle call"
    [ "$h0" = "$(lint_hash "$X/$LINT_AUTH")" ] || fail "T4 [$M]: a source file changed"
  )
  ok "#1147 T4 [$M]: busy lock → exit 75, evidence and sources unchanged, no Gradle call"
done

# T5: --lint-fix formats exactly the projects that own a changed Kotlin file, and says what changed.
X="$T/lint-t5"; pgres::_fixture "$X"
mkdir -p "$X/modules/web/src/main/kotlin/co/x"
printf 'package co.x\n// unformatted\n' > "$X/modules/auth/src/main/kotlin/co/x/Other.kt"
printf 'package co.x\n// unformatted\n' > "$X/modules/web/src/main/kotlin/co/x/Sentinel.kt"
(cd "$X" && git add modules/auth/src/main/kotlin/co/x/Other.kt modules/web/src/main/kotlin/co/x/Sentinel.kt && git commit -qm 'committed, unchanged')
printf '// unformatted\n' >> "$X/$LINT_AUTH"
OTHER=modules/auth/src/main/kotlin/co/x/Other.kt; SENTINEL=modules/web/src/main/kotlin/co/x/Sentinel.kt
h_auth="$(lint_hash "$X/$LINT_AUTH")"; h_other="$(lint_hash "$X/$OTHER")"; h_sentinel="$(lint_hash "$X/$SENTINEL")"
rc=0; run_fixture "$X" --lint-fix || rc=$?
[ "$h_sentinel" = "$(lint_hash "$X/$SENTINEL")" ] || fail 'T5: Sentinel.kt changed: a project the plan does not select was formatted'
! grep -q 'Sentinel.kt' "$X/pregate.out" || fail 'T5: a heading lists Sentinel.kt'
fmt="$(grep ':ktlintFormat' "$X/pregate-argv.log")"
[ "${fmt%% --continue*}" = ':modules:auth:ktlintFormat :modules:scripting:ktlintFormat :tests:integration-tests:ktlintFormat' ] \
  || fail "T5: format tasks: ${fmt%% --continue*}"
lint_heading() { # fixture first|second → the lines listed under that heading
  awk -v want="$2" '/^formatted by ktlintFormat \(/ {h = "first"; next} /^formatted outside / {h = "second"; next}
    /^  / && h == want {print; next} {h = ""}' "$1/pregate.out"
}
[ "$(lint_heading "$X" first)" = "  $LINT_AUTH"$'\n'"  $OTHER" ] || fail "T5: first heading: $(lint_heading "$X" first)"
[ "$(lint_heading "$X" second)" = "  $OTHER" ] || fail "T5: second heading: $(lint_heading "$X" second)"
[ "$h_auth" != "$(lint_hash "$X/$LINT_AUTH")" ] && [ "$h_other" != "$(lint_hash "$X/$OTHER")" ] || fail 'T5: a formatted file kept its hash'
lint_last "$X" | grep -q ' fix=1 formatted=2 ' || fail "T5: verdict line: $(lint_last "$X")"
[ "$rc" -eq 0 ] || fail "T5: exit $rc"
ok '#1147 T5: --lint-fix formats the three selected projects only; Auth.kt and Other.kt listed, Other.kt as outside the diff'

# T6: the formatter's exit never decides; the check does.
X="$T/lint-t6"; pgres::_fixture "$X" fmt-82
rc=0; run_fixture "$X" --lint-fix || rc=$?
[ "$rc" -eq 0 ] || fail "T6: formatter exit 82, check green: exit $rc"
lint_last "$X" | grep -q '^LINT-ONLY PASS ' || fail "T6: verdict line: $(lint_last "$X")"
printf 'fmt-82-red\n' > "$X/.standin-mode"
rc=0; run_fixture "$X" --lint-fix || rc=$?
[ "$rc" -eq 1 ] || fail "T6: formatter exit 82, check red: exit $rc"
lint_last "$X" | grep -qE '^LINT-ONLY FAIL .* lint=81 ' || fail "T6: verdict line: $(lint_last "$X")"
ok '#1147 T6: formatter exit 82 → PASS on a green check, FAIL (lint=81) on a red one'

# T7: no changed Kotlin file in a project → no format call.
X="$T/lint-t7"; pgres::_fixture "$X"
(cd "$X" && git add -A && git commit -qm 'the Kotlin changes, committed')
mkdir -p "$X/docs"; printf '# notes\n' > "$X/docs/notes.md"
rc=0; run_fixture "$X" --lint-fix || rc=$?
[ "$rc" -eq 0 ] || fail "T7: exit $rc"
[ "$(lint_argv_n "$X")" -eq 1 ] || fail "T7: $(lint_argv_n "$X") Gradle calls"
! grep -q 'ktlintFormat' "$X/pregate-argv.log" || fail 'T7: a format call'
lint_last "$X" | grep -q ' fix=1 formatted=0 ' || fail "T7: verdict line: $(lint_last "$X")"
ok '#1147 T7: only a .md changed → no format call, exactly one Gradle call, fix=1 formatted=0'

# T8: every Gradle call of T1, T2 and T5, the format calls included, carries the serial limits.
fmt_calls=0
for log in "$T"/lint-t1--lint-only/pregate-argv.log "$T"/lint-t1--lint-fix/pregate-argv.log \
           "$T"/lint-t2--lint-only/pregate-argv.log "$T"/lint-t2--lint-fix/pregate-argv.log "$T"/lint-t5/pregate-argv.log; do
  while IFS= read -r args; do
    [[ "$args" == *'--no-parallel --max-workers=1 -Pdp.test.forks=1 -Pdp.test.forks.e2e=1'* ]] || fail "T8: unbounded Gradle call: $args"
    [[ " $args " == *' --build-cache '* ]] || fail "T8: no --build-cache: $args"
    [[ " $args " == *' -Pdp.test.heap=2g '* ]] || fail "T8: no -Pdp.test.heap=2g: $args"
    [[ "$args" != *':ktlintFormat '* ]] || fmt_calls=$((fmt_calls + 1))
  done < "$log"
done
[ "$fmt_calls" -ge 3 ] || fail "T8: only $fmt_calls format calls checked"
ok "#1147 T8: every Gradle call of T1, T2 and T5 ($fmt_calls format calls among them) carries the serial limits and --build-cache"

# T9 [M]: a symlinked .pregate-logs is refused as a full run refuses it.
for M in "${LINT_MODES[@]}"; do
  X="$T/lint-t9$M"; pgres::_fixture "$X"; mkdir "$T/lint-t9-outside$M"
  ln -s "$T/lint-t9-outside$M" "$X/.pregate-logs"
  rc_full=0; (cd "$X" && XDG_CACHE_HOME="$X/.fixture-cache" bash scripts/pregate.sh HEAD > "$T/lint-t9-full.out" 2>&1) || rc_full=$?
  rc=0; (cd "$X" && XDG_CACHE_HOME="$X/.fixture-cache" bash scripts/pregate.sh "$M" HEAD > "$T/lint-t9.out" 2>&1) || rc=$?
  [ -z "$(ls -A "$T/lint-t9-outside$M")" ] || fail "T9 [$M]: written behind the link: $(ls -A "$T/lint-t9-outside$M")"
  [ "$rc" -eq "$rc_full" ] && [ "$rc" -eq 1 ] || fail "T9 [$M]: exit $rc, a full run exits $rc_full"
  grep -qxF 'Refusing symlinked evidence root' "$T/lint-t9.out" || fail "T9 [$M]: not the full run's message: $(cat "$T/lint-t9.out")"
  [ ! -e "$X/pregate-argv.log" ] || fail "T9 [$M]: a Gradle call"
  ok "#1147 T9 [$M]: symlinked .pregate-logs refused with the full run's message and exit 1; nothing behind the link"
done

# T10: dirty= is the working tree's porcelain line count, and a lint run changes no line of it.
X="$T/lint-t10"; pgres::_fixture "$X"
mkdir -p "$X/.fixture-cache"; : > "$X/.fixture-cache/.present"
lint_lines() { printf '%s\n' "$1" | sed '/^$/d' | wc -l; }
s0="$(git -C "$X" status --porcelain)"
rc=0; run_fixture "$X" --lint-only || rc=$?
s1="$(git -C "$X" status --porcelain)"
[ "$rc" -eq 0 ] && [ "$s0" = "$s1" ] || fail "T10: first run exit $rc or the porcelain changed"
d1="$(lint_last "$X" | sed -nE 's/.* dirty=([0-9]+) .*/\1/p')"
[ "$d1" = "$(lint_lines "$s0")" ] || fail "T10: dirty=$d1, porcelain has $(lint_lines "$s0") lines"
printf '// one more\n' >> "$X/modules/auth/build.gradle.kts"
s2="$(git -C "$X" status --porcelain)"
rc=0; run_fixture "$X" --lint-only || rc=$?
s3="$(git -C "$X" status --porcelain)"
[ "$rc" -eq 0 ] && [ "$s2" = "$s3" ] || fail "T10: second run exit $rc or the porcelain changed"
d2="$(lint_last "$X" | sed -nE 's/.* dirty=([0-9]+) .*/\1/p')"
[ "$d2" = "$(lint_lines "$s2")" ] && [ "$d2" -eq "$((d1 + 1))" ] || fail "T10: dirty=$d2 after one more edit (first $d1)"
ok "#1147 T10: dirty=$d1 then $d2, each the porcelain's line count, which the runs left unchanged"

# T11: buildSrc maps to :buildSrc; a Kotlin file under no project is neither formatted nor listed.
X="$T/lint-t11"; pgres::_fixture "$X"
printf '// unformatted\n' >> "$X/buildSrc/src/main/kotlin/CommonConventionsPlugin.kt"
printf '// unformatted\n' > "$X/scripts/tool.kts"
rc=0; run_fixture "$X" --lint-fix || rc=$?
fmt="$(grep ':ktlintFormat' "$X/pregate-argv.log")"; fmt="${fmt%% --continue*}"
[[ " $fmt " == *' :buildSrc:ktlintFormat '* ]] || fail "T11: :buildSrc:ktlintFormat missing: $fmt"
[[ " $fmt " == *' :tests:integration-tests:ktlintFormat '* ]] || fail "T11: :tests:integration-tests:ktlintFormat missing: $fmt"
printf '%s\n' $fmt | LC_ALL=C sort -c || fail "T11: tasks not in byte order: $fmt"
[ "$fmt" = ':buildSrc:ktlintFormat :modules:auth:ktlintFormat :modules:scripting:ktlintFormat :tests:integration-tests:ktlintFormat' ] \
  || fail "T11: a task for a file under no project: $fmt"
! grep -q 'scripts/tool.kts' "$X/pregate.out" || fail 'T11: scripts/tool.kts listed'
grep -qx '// unformatted' "$X/scripts/tool.kts" || fail 'T11: scripts/tool.kts formatted'
[ "$rc" -eq 0 ] || fail "T11: exit $rc"
ok '#1147 T11: :buildSrc and :tests:integration-tests formatted, byte order, nothing for scripts/tool.kts'

# T12: the lint verdict file is appended to, and never holds a PRE-GATE line.
X="$T/lint-t12"; pgres::_fixture "$X"
rc=0; run_fixture "$X" --lint-only || rc=$?; [ "$rc" -eq 0 ] || fail "T12: green run exit $rc"
printf 'fail-1\n' > "$X/.standin-mode"
rc=0; run_fixture "$X" --lint-only || rc=$?; [ "$rc" -eq 1 ] || fail "T12: red run exit $rc"
[ "$(wc -l < "$X/.pregate-logs/lint-only-verdict.log")" -eq 2 ] || fail "T12: $(wc -l < "$X/.pregate-logs/lint-only-verdict.log") lines"
head -n 1 "$X/.pregate-logs/lint-only-verdict.log" | grep -q '^LINT-ONLY PASS ' || fail 'T12: the first line is gone'
[ "$(grep -c '^PRE-GATE ' "$X/.pregate-logs/lint-only-verdict.log" || true)" -eq 0 ] || fail 'T12: a PRE-GATE line'
ok '#1147 T12: two runs, two appended LINT-ONLY lines, no PRE-GATE line'

# T13: reaching this line means every earlier case of this file ran green (fail() exits at the first red).
ok '#1147 T13: every existing case above ran green before the lint cases; T1 saw the full run PASS'

# T14: a red check with no source position prints findings (0) and the log's last 24 lines.
X="$T/lint-t14"; pgres::_fixture "$X" lint-print-3
rc=0; run_fixture "$X" --lint-only || rc=$?
[ "$rc" -eq 1 ] || fail "T14: exit $rc"
grep -qxF 'findings (0):' "$X/pregate.out" || fail 'T14: findings (0) missing'
for n in $(seq -w 7 30); do grep -qx "audit line $n" "$X/pregate.out" || fail "T14: audit line $n missing"; done
! grep -qx 'audit line 06' "$X/pregate.out" || fail 'T14: more than 24 lines'
grep -A1 -x 'audit line 30' "$X/pregate.out" | tail -n 1 | grep -qxF "full log: $X/.pregate-logs/lint-only.log" || fail 'T14: the log path does not follow'
ok '#1147 T14: findings (0), then the log'"'"'s last 24 lines (07 to 30), then its path'

# T15: at most 200 findings, then the count of the rest, then the log's path.
X="$T/lint-t15"; pgres::_fixture "$X" lint-print-2
rc=0; run_fixture "$X" --lint-only || rc=$?
[ "$rc" -eq 1 ] || fail "T15: exit $rc"
grep -qxF 'findings (205):' "$X/pregate.out" || fail "T15: $(grep '^findings' "$X/pregate.out")"
[ "$(grep -cE '^  .*\.kt:[0-9]+:[0-9]+' "$X/pregate.out")" -eq 200 ] || fail "T15: $(grep -cE '^  .*\.kt:[0-9]+:[0-9]+' "$X/pregate.out") finding lines printed"
grep -A2 -xF "  $LINT_AUTH:200:1: finding 200 [LongMethod]" "$X/pregate.out" | tail -n 2 > "$T/lint-t15.tail"
[ "$(cat "$T/lint-t15.tail")" = "  … and 5 more"$'\n'"full log: $X/.pregate-logs/lint-only.log" ] || fail "T15: after the 200th: $(cat "$T/lint-t15.tail")"
ok '#1147 T15: findings (205), 200 printed, "… and 5 more", then the log'"'"'s path'

# T16: each lint file name must be absent or a plain single-link file, before any Gradle call.
X="$T/lint-t16"; pgres::_fixture "$X"
run_fixture "$X" || fail 'T16: the full fixture run failed'
printf 'outside the fixture\n' > "$T/lint-t16-outside"
t16_run() { # flag → rc; stdout in lint-t16.out, stderr in lint-t16.err
  rc=0; (cd "$X" && XDG_CACHE_HOME="$X/.fixture-cache" bash scripts/pregate.sh "$1" HEAD > "$T/lint-t16.out" 2> "$T/lint-t16.err") || rc=$?
}
for name in lint-only.log lint-only-verdict.log; do
  other=lint-only-verdict.log; [ "$name" = lint-only.log ] || other=lint-only.log
  p="$X/.pregate-logs/$name"
  for shape in symlink-to-verdict symlink-outside hardlink-to-verdict directory; do
    cp "$X/.pregate-logs/0-verdict.log" "$T/lint-t16-verdict"; cp "$T/lint-t16-outside" "$T/lint-t16-outside.copy"
    case "$shape" in
      symlink-to-verdict) ln -s 0-verdict.log "$p" ;;
      symlink-outside) ln -s "$T/lint-t16-outside" "$p" ;;
      hardlink-to-verdict) ln "$X/.pregate-logs/0-verdict.log" "$p" ;;
      directory) mkdir "$p" ;;
    esac
    n0="$(lint_argv_n "$X")"
    t16_run --lint-only
    cmp -s "$T/lint-t16-verdict" "$X/.pregate-logs/0-verdict.log" || fail "T16 [$name, $shape]: 0-verdict.log changed"
    cmp -s "$T/lint-t16-outside.copy" "$T/lint-t16-outside" || fail "T16 [$name, $shape]: the outside file changed"
    [ "$rc" -eq 1 ] || fail "T16 [$name, $shape]: exit $rc"
    grep -qxF "Refusing lint output that is not a plain file: $p" "$T/lint-t16.err" || fail "T16 [$name, $shape]: stderr: $(cat "$T/lint-t16.err")"
    [ "$n0" = "$(lint_argv_n "$X")" ] || fail "T16 [$name, $shape]: a Gradle call"
    [ ! -e "$X/.pregate-logs/$other" ] && [ ! -L "$X/.pregate-logs/$other" ] || fail "T16 [$name, $shape]: $other created"
    if [ "$shape" = directory ]; then rmdir "$p"; else rm "$p"; fi
  done
  ok "#1147 T16 [$name]: a symlink to 0-verdict.log, one outside, a hard link and a directory are refused before any Gradle call"
done
printf '// unformatted\n' >> "$X/$LINT_AUTH"; h0="$(lint_hash "$X/$LINT_AUTH")"
for name in lint-only.log lint-only-verdict.log; do
  p="$X/.pregate-logs/$name"; ln -s 0-verdict.log "$p"
  cp "$X/.pregate-logs/0-verdict.log" "$T/lint-t16-verdict"; n0="$(lint_argv_n "$X")"
  t16_run --lint-fix
  [ "$n0" = "$(lint_argv_n "$X")" ] || fail "T16 [--lint-fix, $name]: a Gradle call before the refusal"
  [ "$h0" = "$(lint_hash "$X/$LINT_AUTH")" ] || fail "T16 [--lint-fix, $name]: the formatter ran"
  cmp -s "$T/lint-t16-verdict" "$X/.pregate-logs/0-verdict.log" || fail "T16 [--lint-fix, $name]: 0-verdict.log changed"
  [ "$rc" -eq 1 ] && grep -qxF "Refusing lint output that is not a plain file: $p" "$T/lint-t16.err" || fail "T16 [--lint-fix, $name]: exit $rc"
  rm "$p"
done
t16_run --lint-only; [ "$rc" -eq 0 ] || fail "T16: control, first run exit $rc"
[ -f "$X/.pregate-logs/lint-only.log" ] && [ -f "$X/.pregate-logs/lint-only-verdict.log" ] || fail 'T16: control files missing'
t16_run --lint-only; [ "$rc" -eq 0 ] || fail "T16: control, plain files left by an earlier run: exit $rc"
ok '#1147 T16 [--lint-fix]: both symlinks refused before the formatter; control: plain files from an earlier run → exit 0'
# T17: path identity under git's quoting. git prints a name that holds a non-ASCII byte (core.quotePath,
# on by default), a quote or a backslash in a quoted, escaped display form; --lint-fix must select
# the project and answer "one of the lane's changes" from the raw path. Three sources of a changed
# path: untracked, modified in the working tree, committed since the base.
X="$T/lint-t17"; pgres::_fixture "$X"
(cd "$X" && git config core.quotePath true && git add -A && git commit -qm 'the standing changes, committed')
T17_DIR=modules/auth/src/main/kotlin/co/x
T17_CAFE="$T17_DIR/Café.kt"; T17_QUOTE="$T17_DIR/Quo\"te.kt"; T17_SLASH="$T17_DIR/Back\\slash.kt"; T17_OTHER="$T17_DIR/Other.kt"
printf '// unformatted\n' > "$X/$T17_CAFE"
# The floor: the plan really prints the display form here, so the case below is not vacuous.
(cd "$X" && bash scripts/pregate.sh --plan HEAD) | grep -qxF '"modules/auth/src/main/kotlin/co/x/Caf\303\251.kt"' \
  || fail 'T17: the plan does not print the quoted display form; the case would prove nothing'
h_cafe="$(lint_hash "$X/$T17_CAFE")"
rc=0; run_fixture "$X" --lint-fix || rc=$?
fmt="$(grep ':ktlintFormat' "$X/pregate-argv.log" || true)"
[ "${fmt%% --continue*}" = ':modules:auth:ktlintFormat' ] || fail "T17 [alone]: format tasks: ${fmt%% --continue*}"
[ "$h_cafe" != "$(lint_hash "$X/$T17_CAFE")" ] || fail 'T17 [alone]: Café.kt was not formatted'
[ "$(lint_heading "$X" first)" = "  $T17_CAFE" ] || fail "T17 [alone]: first heading: $(lint_heading "$X" first)"
grep -qx "formatted outside the lane's changed files (0):" "$X/pregate.out" || fail 'T17 [alone]: Café.kt listed outside the changes'
lint_last "$X" | grep -q ' fix=1 formatted=1 ' || fail "T17 [alone]: verdict line: $(lint_last "$X")"
[ "$rc" -eq 0 ] || fail "T17 [alone]: exit $rc"
ok '#1147 T17 [alone]: an untracked Café.kt selects :modules:auth, is formatted and is one of the changes'

printf 'package co.x\n// unformatted\n' > "$X/$T17_OTHER"
(cd "$X" && git add -A && git commit -qm 'Café.kt and an unchanged neighbour, committed')
printf '// unformatted\n' >> "$X/$T17_CAFE"; printf '// unformatted\n' >> "$X/$LINT_AUTH"
printf '// unformatted\n' > "$X/$T17_QUOTE"; printf '// unformatted\n' > "$X/$T17_SLASH"
: > "$X/pregate-argv.log"
rc=0; run_fixture "$X" --lint-fix || rc=$?
[ "$(lint_heading "$X" first)" = "  $LINT_AUTH"$'\n'"  $T17_SLASH"$'\n'"  $T17_CAFE"$'\n'"  $T17_OTHER"$'\n'"  $T17_QUOTE" ] \
  || fail "T17 [with other changes]: first heading (raw paths, byte order): $(lint_heading "$X" first)"
[ "$(lint_heading "$X" second)" = "  $T17_OTHER" ] || fail "T17 [with other changes]: second heading: $(lint_heading "$X" second)"
lint_last "$X" | grep -q ' fix=1 formatted=5 ' || fail "T17 [with other changes]: verdict line: $(lint_last "$X")"
[ "$rc" -eq 0 ] || fail "T17 [with other changes]: exit $rc"
ok '#1147 T17 [with other changes]: a modified Café.kt and untracked names with a quote and a backslash are listed raw, in byte order; only Other.kt is outside'

(cd "$X" && git add -A && git commit -qm 'all of it, committed')
printf '// unformatted\n' >> "$X/$T17_CAFE"
(cd "$X" && git add -A && git commit -qm 'only Café.kt since the base')
: > "$X/pregate-argv.log"
rc=0; (cd "$X" && XDG_CACHE_HOME="$X/.fixture-cache" bash scripts/pregate.sh --lint-fix HEAD~1 > pregate.out 2>&1) || rc=$?
fmt="$(grep ':ktlintFormat' "$X/pregate-argv.log" || true)"
[ "${fmt%% --continue*}" = ':modules:auth:ktlintFormat' ] || fail "T17 [committed]: format tasks: ${fmt%% --continue*}"
[ "$(lint_heading "$X" first)" = "  $T17_CAFE" ] || fail "T17 [committed]: first heading: $(lint_heading "$X" first)"
grep -qx "formatted outside the lane's changed files (0):" "$X/pregate.out" || fail 'T17 [committed]: Café.kt listed outside the changes'
[ "$rc" -eq 0 ] || fail "T17 [committed]: exit $rc"
ok '#1147 T17 [committed]: a Café.kt changed in a commit since the base selects :modules:auth and is one of the changes'

# TAP preservation across back-to-back gate invocations: a failed cycle1-2-build archives fresh
# Node TAP files under <log>.tap before cycle1-3-incremental wipes build/editor-js-test-relay/*.tap;
# stale TAP files older than <log>.started and symlinks are ignored, and a green re-run clears stale
# <log>.tap directories.
tap_case="$T/tap-preserve"
mkdir -p "$tap_case/logs" "$tap_case/modules/web/build/editor-js-test-relay" "$tap_case/modules/web/build/editor-js-test"
printf 'TAP version 13\nnot ok 1 - stale failure\n' > "$tap_case/modules/web/build/editor-js-test/stale.test.mjs.tap"
touch -d '2026-01-01T00:00:00Z' "$tap_case/modules/web/build/editor-js-test/stale.test.mjs.tap"
: > "$tap_case/logs/cycle1-2-build.log.started"
: > "$tap_case/logs/cycle1-2-build.log"
printf 'TAP version 13\nnot ok 1 - A.1 reference relay passes\n  ---\n  R10.non-stream-total\n  ...\n' \
  > "$tap_case/modules/web/build/editor-js-test-relay/dashboard-relay-check.test.mjs.tap"
ln -s "$tap_case/modules/web/build/editor-js-test-relay/dashboard-relay-check.test.mjs.tap" \
  "$tap_case/modules/web/build/editor-js-test-relay/linked.tap"
mkdir -p "$tap_case/outside/editor-js-test" "$tap_case/modules/linked-mod"
printf 'TAP version 13\nnot ok 1 - outside build tree\n' > "$tap_case/outside/editor-js-test/outside.test.mjs.tap"
ln -s "$tap_case/outside" "$tap_case/modules/linked-mod/build"
gate_after_invocation 1 "$tap_case/logs/cycle1-2-build.log" "$tap_case/modules"
# Simulate cycle1-3-incremental resetTapDirectory wiping and replacing the build directory TAP:
rm -rf "$tap_case/modules/web/build/editor-js-test-relay"
mkdir -p "$tap_case/modules/web/build/editor-js-test-relay"
printf 'TAP version 13\nok 1 - A.1 reference relay passes\n' \
  > "$tap_case/modules/web/build/editor-js-test-relay/dashboard-relay-check.test.mjs.tap"
: > "$tap_case/logs/cycle1-3-incremental.log.started"
: > "$tap_case/logs/cycle1-3-incremental.log"
gate_after_invocation 0 "$tap_case/logs/cycle1-3-incremental.log" "$tap_case/modules"
preserved_tap="$tap_case/logs/cycle1-2-build.log.tap/web/editor-js-test-relay/dashboard-relay-check.test.mjs.tap"
[ -f "$preserved_tap" ] && grep -qF 'not ok 1 - A.1 reference relay passes' "$preserved_tap" \
  || fail 'TAP preservation: failed cycle1-2-build TAP was lost after cycle1-3-incremental wipe'
[ ! -e "$tap_case/logs/cycle1-2-build.log.tap/web/editor-js-test/stale.test.mjs.tap" ] \
  || fail 'TAP preservation: stale TAP older than <log>.started was falsely archived'
[ ! -e "$tap_case/logs/cycle1-2-build.log.tap/web/editor-js-test-relay/linked.tap" ] \
  || fail 'TAP preservation: symlinked TAP was archived'
[ ! -e "$tap_case/logs/cycle1-2-build.log.tap/linked-mod" ] \
  || fail 'TAP preservation: TAP behind a symlinked build ancestor was archived'
[ ! -e "$tap_case/logs/cycle1-3-incremental.log.tap" ] \
  || fail 'TAP preservation: green cycle1-3-incremental created a .tap archive'
gate_after_invocation 0 "$tap_case/logs/cycle1-2-build.log" "$tap_case/modules"
[ ! -e "$tap_case/logs/cycle1-2-build.log.tap" ] \
  || fail 'TAP preservation: green re-run did not clear prior <log>.tap archive'
ok 'TAP preservation: gate_after_invocation preserves fresh failed TAP across resetTapDirectory, ignores stale/symlink TAP, and clears on green'
