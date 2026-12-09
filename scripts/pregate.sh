#!/usr/bin/env bash
# Developer-local handback checks. Full Gate A belongs to the lander.
# --plan [base] is read-only; base defaults to the local main, else origin/main (#757).
# A run stops after failure by default; --continue-on-failure explicitly collects later
# diagnostics. XML and logs survive each completed stage.
# Stage 0 (#797) runs scripts/vuln-scan.sh — Gate A's OSV scan, outbound to api.osv.dev —
# only when the diff changes a gradle.lockfile, gradle/libs.versions.toml or
# gradle/verification-metadata.xml; its exits follow the gate's mapping (200 = offline skip).
# A failed stage names the HotSpot report of a crashed test JVM it left (#773).
# --lint-only / --lint-fix [base] (#1147) run stage 1 alone under the same lock, ktlintFormat first
# for --lint-fix; their own two files, never a lane verdict (DEVELOPMENT.md §9.4 "Lint first").
set -u
ROOT="$(cd "$(dirname "$0")/.." && pwd)"; cd "$ROOT" || exit 2
source "$ROOT/scripts/pregate-2b-lib.sh"
source "$ROOT/scripts/pregate-results-lib.sh"
source "$ROOT/scripts/pregate-plan-lib.sh"
# The crash-report helper is gate.sh's (one definition, #773); scan-tools.sh owns the
# vuln-scan exit contract's offline sentinel (stage 0, #797).
source "$ROOT/scripts/lib/gate-stages.sh"
source "$ROOT/scripts/lib/scan-tools.sh"
BASE=; preview=0; diagnostic=0; selftest=0; base_set=0; help=0; lint=
usage() { echo 'Usage: pregate.sh [--plan | --continue-on-failure | --lint-only | --lint-fix] [base-ref] | --self-test  (base-ref default: main, else origin/main)'; }
for arg in "$@"; do
  case "$arg" in
    --plan) [ "$preview" -eq 0 ] || { usage >&2; exit 2; }; preview=1 ;;
    --continue-on-failure) [ "$diagnostic" -eq 0 ] || { usage >&2; exit 2; }; diagnostic=1 ;;
    --self-test) selftest=1 ;;
    --lint-only|--lint-fix) [ -z "$lint" ] || { usage >&2; exit 2; }; lint="${arg#--lint-}" ;;
    --help|-h) help=1 ;;
    -*) echo "Unknown argument: $arg" >&2; usage >&2; exit 2 ;;
    *) [ "$base_set" -eq 0 ] || { usage >&2; exit 2; }; BASE="$arg"; base_set=1 ;;
  esac
done
# #1147: a lint mode is a mode of its own: never with --plan, --continue-on-failure or --self-test.
if [ -n "$lint" ] && { [ "$preview" -eq 1 ] || [ "$diagnostic" -eq 1 ] || [ "$selftest" -eq 1 ]; }; then
  usage >&2; exit 2
fi
if [ "$help" -eq 1 ]; then
  [ "$#" -eq 1 ] || { usage >&2; exit 2; }; usage; exit 0
fi
if [ "$selftest" -eq 1 ]; then
  [ "$#" -eq 1 ] || { usage >&2; exit 2; }
  # Fixture wrappers start no JVM: the box's free memory must not decide this verdict
  # (CI's 7 GB runner sits under the default floor). The floor's own cases set it.
  unset DATAPIPELINES_PREGATE_PROFILE
  export DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB=0
  set +m
  st_dir="$(mktemp -d)" || exit 2
  st_pids=()
  st_sids=()
  st_own_pgid="$(ps -o pgid= -p $$ 2>/dev/null | tr -d ' ')"
  st_own_sid="$(ps -o sid= -p $$ 2>/dev/null | tr -d ' ')"
  st_collect_sessions() {
    local root="$1" child sid
    [ -n "${st_own_sid:-}" ] || return 0
    sid="$(ps -o sid= -p "$root" 2>/dev/null | tr -d ' ')"
    if [ -n "${sid:-}" ] && [ "$sid" != "0" ] && [ "$sid" != "$st_own_sid" ]; then
      printf '%s\n' "$sid"
    fi
    for child in $(ps -o pid= --ppid "$root" 2>/dev/null); do
      st_collect_sessions "$child"
    done
  }
  st_signal_sessions() {
    local sig="$1" target="$2" p g s
    [ -n "${st_own_sid:-}" ] && [ -n "${st_own_pgid:-}" ] && [ "$target" != "$st_own_sid" ] || return 0
    while read -r p g s; do
      [ "$s" = "$target" ] || continue
      if [ -n "${g:-}" ] && [ "$g" != "0" ] && [ "$g" != "$st_own_pgid" ]; then
        kill "-$sig" -- "-$g" 2>/dev/null || true
      fi
      kill "-$sig" "$p" 2>/dev/null || true
    done < <(ps -eo pid=,pgid=,sid= 2>/dev/null)
  }
  st_session_alive() {
    local target="$1"
    ps -eo sid= 2>/dev/null | awk -v s="$target" '$1 == s { found=1; exit } END { exit !found }'
  }
  st_register() {
    local idx="$1" pid="$2" sid
    st_pids[$idx]="$pid"
    if [ -n "${st_own_sid:-}" ] && [ "$pid" != "$st_own_sid" ]; then
      sid="$(ps -o sid= -p "$pid" 2>/dev/null | tr -d ' ')"
      if [ -n "${sid:-}" ] && [ "$sid" != "0" ] && [ "$sid" != "$st_own_sid" ]; then
        st_sids[$idx]="$sid"
      else
        # With set +m, setsid -w becomes session leader sid=pid once exec'd; remember pid as owned sid candidate.
        st_sids[$idx]="$pid"
      fi
    fi
  }
  st_cleanup() {
    local pid sid any=0 i alive
    local -A seen_sids=() seen_pids=()
    st_scan_sids() {
      for sid in "${st_sids[@]}"; do
        [ -n "$sid" ] && [ -n "${st_own_sid:-}" ] && [ "$sid" != "$st_own_sid" ] && seen_sids["$sid"]=1
      done
      for pid in "${st_pids[@]}"; do
        [ -n "$pid" ] || continue
        seen_pids["$pid"]=1
        while read -r sid; do
          [ -n "${sid:-}" ] && seen_sids["$sid"]=1
        done < <(st_collect_sessions "$pid")
      done
    }
    for pid in "${st_pids[@]}"; do [ -n "$pid" ] && any=1; done
    for sid in "${st_sids[@]}"; do [ -n "$sid" ] && any=1; done
    if [ "$any" -eq 1 ]; then
      st_scan_sids
      for sid in "${!seen_sids[@]}"; do st_signal_sessions TERM "$sid"; done
      for pid in "${!seen_pids[@]}"; do kill -TERM "$pid" 2>/dev/null || true; done
      for i in 1 2 3 4 5; do
        st_scan_sids
        alive=0
        for sid in "${!seen_sids[@]}"; do
          if st_session_alive "$sid"; then
            st_signal_sessions TERM "$sid"
            alive=1
          fi
        done
        for pid in "${!seen_pids[@]}"; do kill -0 "$pid" 2>/dev/null && alive=1; done
        [ "$alive" -eq 1 ] || break
        sleep 0.1
      done
      for i in 1 2 3 4 5 6 7 8 9 10; do
        st_scan_sids
        alive=0
        for sid in "${!seen_sids[@]}"; do
          if st_session_alive "$sid"; then
            st_signal_sessions KILL "$sid"
            alive=1
          fi
        done
        for pid in "${!seen_pids[@]}"; do
          if kill -0 "$pid" 2>/dev/null; then
            kill -KILL "$pid" 2>/dev/null || true
            alive=1
          fi
        done
        [ "$alive" -eq 1 ] || break
        sleep 0.1
      done
      for pid in "${st_pids[@]}"; do
        [ -n "$pid" ] || continue
        wait "$pid" 2>/dev/null || true
      done
    fi
    rm -rf "$st_dir"
  }
  st_launching=1
  st_interrupted=0
  trap st_cleanup EXIT
  trap 'st_interrupted=1; [ "$st_launching" -eq 0 ] && exit 143' TERM INT
  setsid -w bash -c 'source "$1/scripts/pregate-2b-lib.sh"; pg2b::self_test' _ "$ROOT" >"$st_dir/sel.out" 2>"$st_dir/sel.err" & p_sel=$!; st_register 0 "$p_sel"
  setsid -w bash -c 'source "$1/scripts/pregate-results-lib.sh"; pgres::self_test' _ "$ROOT" >"$st_dir/res.out" 2>"$st_dir/res.err" & p_res=$!; st_register 1 "$p_res"
  setsid -w bash "$ROOT/scripts/pregate-safety-test.sh" >"$st_dir/safe.out" 2>"$st_dir/safe.err" & p_safe=$!; st_register 2 "$p_safe"
  setsid -w bash "$ROOT/scripts/temp-hygiene-test.sh" >"$st_dir/hyg.out" 2>"$st_dir/hyg.err" & p_hyg=$!; st_register 3 "$p_hyg"
  setsid -w bash -c 'source "$1/scripts/lib/scan-tools.sh"; scan_tools::self_test' _ "$ROOT" >"$st_dir/scan.out" 2>"$st_dir/scan.err" & p_scan=$!; st_register 4 "$p_scan"
  st_launching=0
  trap - TERM INT
  [ "$st_interrupted" -eq 0 ] || exit 143
  wait "$p_sel"; s_sel=$?; st_pids[0]=; st_session_alive "${st_sids[0]:-}" || st_sids[0]=
  wait "$p_res"; s_res=$?; st_pids[1]=; st_session_alive "${st_sids[1]:-}" || st_sids[1]=
  wait "$p_safe"; s_safe=$?; st_pids[2]=; st_session_alive "${st_sids[2]:-}" || st_sids[2]=
  wait "$p_hyg"; s_hyg=$?; st_pids[3]=; st_session_alive "${st_sids[3]:-}" || st_sids[3]=
  wait "$p_scan"; s_scan=$?; st_pids[4]=; st_session_alive "${st_sids[4]:-}" || st_sids[4]=
  for st_name in sel res safe hyg scan; do
    [ ! -s "$st_dir/$st_name.out" ] || cat "$st_dir/$st_name.out"
    [ ! -s "$st_dir/$st_name.err" ] || cat "$st_dir/$st_name.err" >&2
  done
  [ "$s_scan" -eq 0 ] && [ "$s_sel" -eq 0 ] && [ "$s_res" -eq 0 ] && [ "$s_safe" -eq 0 ] && [ "$s_hyg" -eq 0 ]; exit $?
fi
[ "$preview" -eq 0 ] || [ "$diagnostic" -eq 0 ] || { usage >&2; exit 2; }
# A checkout may opt into an installed resource launcher for ordinary runs and previews.
# The launcher sets the profile before re-entering this script; this script owns the slot.
if [[ -z ${DATAPIPELINES_PREGATE_PROFILE:-} ]]; then
  runner=$(git config --local --get datapipelines.pregateRunner) || {
    rc=$?; [[ $rc == 1 ]] || exit "$rc"
  }
  if [[ -n $runner ]]; then exec "$runner" pregate "$@"; fi
fi
# Lanes are cut from the LOCAL main, which runs ahead of origin/main while a landed batch
# waits for CI on next; an origin/main base plans that whole batch too (#757, #752). CI's
# checkout has no local main, so origin/main stays the fallback. An explicit base wins.
PG_BASE_SOURCE=explicit
if [ "$base_set" -eq 0 ]; then
  if git show-ref --verify --quiet refs/heads/main; then
    BASE=main; PG_BASE_SOURCE=default:main
    if git show-ref --verify --quiet refs/remotes/origin/main; then
      read -r ahead behind < <(git rev-list --left-right --count origin/main...main) || exit 2
      PG_BASE_SOURCE="$PG_BASE_SOURCE; origin/main is $behind behind"
      [ "$ahead" -eq 0 ] || PG_BASE_SOURCE="$PG_BASE_SOURCE, $ahead ahead"
    fi
  else
    BASE=origin/main; PG_BASE_SOURCE=default:origin/main
  fi
fi
[ "$preview" -eq 1 ] || start="$(pgres::now_ms)" || exit 1
# A lint mode names its usage on a base that does not resolve (#1147); a full run's output is unchanged.
pgplan::build "$BASE" || { rc=$?; [ -z "$lint" ] || usage >&2; exit "$rc"; }
if [ "$preview" -eq 1 ]; then pgplan::print; exit $?; fi
# #1147 — the lint mode (DEVELOPMENT.md §9.4 "Lint first"): stage 1 alone, never a lane verdict. It
# runs after the plan, the lock and the refusal of a symlinked .pregate-logs, and shares those with
# the full run and nothing else: no run directory, manifest or prune, no 0-verdict.log or 1-lint.log,
# no stage 0 or 2 to 4. The temp-hygiene step is skipped: no test JVM starts, so no test temp files.
pregate_lint() { # only|fix → 0 PASS, 1 FAIL or refused
  local mode="$1" fix=0 log="$LOGDIR/lint-only.log" verdict="$LOGDIR/lint-only-verdict.log"
  local p fmt_rc=0 lint_rc porcelain dirty formatted=0 outcome finish line
  local -a largs=() projects=() tasks=() changed=() outside=()
  local -A before=() after=() planned=()
  [ "$mode" = only ] || fix=1
  # L10: each name is absent or a plain single-link file, BEFORE any Gradle call and before either
  # is opened, so an alias of 0-verdict.log (or of anything) never turns a lint run into a change of
  # lane evidence. Test and open are two steps: the lock keeps other lane checks out and nothing else
  # writes these two names, so that window is accepted, not closed.
  for p in "$log" "$verdict"; do
    if [ -L "$p" ] || { [ -e "$p" ] && ! { [ -f "$p" ] && [ -n "$(find "$p" -maxdepth 0 -type f -links 1)" ]; }; }; then
      echo "Refusing lint output that is not a plain file: $p" >&2; return 1
    fi
  done
  pgplan::args 1 largs
  echo "Lint first base=$BASE ($PG_BASE_SOURCE) merge-base=$PG_MB head=$PG_HEAD — stage 1 only; never a lane verdict"
  if [ "$fix" -eq 1 ]; then
    # Path identity is the raw path, never git's display form (PG_FILES): one inventory selects
    # the projects and answers "is this file one of the lane's changes". Read before either file is opened.
    pgplan::raw_files || { echo 'lint: cannot list the changed files' >&2; return 1; }
    printf '== ktlintFormat ==\n' > "$log" || return 1
    mapfile -d '' -t projects < <(pgplan::format_projects)
    if [ "${#projects[@]}" -gt 0 ]; then
      tasks=("${projects[@]/%/:ktlintFormat}")
      pregate_lint_hashes before || { echo 'lint: cannot hash the working tree' >&2; return 1; }
      ./gradlew "${tasks[@]}" --continue "${PG_COMMON[@]}" 9>&- 10>&- 11>&- >> "$log" 2>&1; fmt_rc=$?
      pregate_lint_hashes after || { echo 'lint: cannot hash the working tree' >&2; return 1; }
      for p in "${PG_RAW_FILES[@]}"; do planned["$p"]=1; done
      for p in "${!after[@]}"; do
        [ "${before[$p]:-}" = "${after[$p]}" ] || changed+=("$p")
      done
      # Listed in byte order of the path, whatever the hashes are.
      [ "${#changed[@]}" -eq 0 ] || mapfile -d '' -t changed < <(printf '%s\0' "${changed[@]}" | LC_ALL=C sort -z)
      for p in "${changed[@]}"; do
        [ -n "${planned[$p]:-}" ] || outside+=("$p")
      done
      formatted="${#changed[@]}"
      echo "ktlintFormat ${tasks[*]}: exit $fmt_rc (the check below decides)"
    else
      printf 'nothing to format: no changed .kt or .kts file in a Gradle project\n' >> "$log" || return 1
      echo 'ktlintFormat: not run — no changed .kt or .kts file in a Gradle project'
    fi
    printf 'formatted by ktlintFormat (%s):\n' "$formatted"
    [ "${#changed[@]}" -eq 0 ] || printf '  %s\n' "${changed[@]}"
    printf "formatted outside the lane's changed files (%s):\n" "${#outside[@]}"
    [ "${#outside[@]}" -eq 0 ] || printf '  %s\n' "${outside[@]}"
    printf '== stage 1 ==\n' >> "$log" || return 1
  else
    printf '== stage 1 ==\n' > "$log" || return 1
  fi
  porcelain="$(git status --porcelain)" || return 1
  dirty="$(printf '%s' "$porcelain" | grep -c '')"
  ./gradlew "${largs[@]}" 9>&- 10>&- 11>&- >> "$log" 2>&1; lint_rc=$?
  finish="$(pgres::now_ms)" || return 1
  outcome=FAIL
  [ "$lint_rc" -ne 0 ] || outcome=PASS
  line="LINT-ONLY $outcome base=$BASE merge-base=${PG_MB:0:8} head=${PG_HEAD:0:8} dirty=$dirty at=$(date -u '+%Y-%m-%dT%H:%M:%SZ') lint=$lint_rc fix=$fix formatted=$formatted elapsed_ms=$((finish - start))"
  printf '%s\n' "$line"
  [ "$outcome" = PASS ] || pregate_lint_findings "$log"
  printf 'full log: %s\n' "$log"
  printf '%s\n' "$line" >> "$verdict" || { echo 'LINT-ONLY FAIL: cannot append the lint verdict' >&2; return 1; }
  [ "$outcome" = PASS ]
}
# The content hash of every tracked and untracked (not ignored) regular file, into the named
# associative array (raw path → sha256): what --lint-fix compares before and after the formatter
# (content, never timestamps). Read NUL-separated, so a path is never a line of text to parse back.
pregate_lint_hashes() { # <associative array name>
  local -n _hashes="$1"; local record; local -a records=()
  _hashes=()
  mapfile -d '' -t records < <(
    set -o pipefail
    git ls-files -z --cached --others --exclude-standard | while IFS= read -r -d '' f; do
      if [ -f "$f" ] && [ ! -L "$f" ]; then printf '%s\0' "$f"; fi
    done | xargs -0 -r sha256sum -z --; printf 'rc=%s\0' "$?")
  [ "${#records[@]}" -gt 0 ] && [ "${records[-1]}" = 'rc=0' ] || return 1
  unset 'records[-1]'
  for record in "${records[@]}"; do _hashes["${record:66}"]="${record:0:64}"; done
}
# L6: the distinct lines of the check's part of the log that name a Kotlin source position, paths
# made relative to the checkout, at most 200; none → the log's last 24 lines.
pregate_lint_findings() { # log
  local n; local -a found=()
  mapfile -t found < <(awk -v root="$ROOT/" '
    function strip(s, p,   i, out) { out = ""; while ((i = index(s, p)) > 0) { out = out substr(s, 1, i - 1); s = substr(s, i + length(p)) } return out s }
    !inside { if ($0 == "== stage 1 ==") inside = 1; next }
    /\.kts?:[0-9]+:[0-9]+/ { line = strip(strip($0, "file://" root), root); if (!seen[line]++) print line }' "$1")
  n="${#found[@]}"
  printf 'findings (%s):\n' "$n"
  if [ "$n" -eq 0 ]; then tail -n 24 "$1"; return 0; fi
  printf '  %s\n' "${found[@]:0:200}"
  [ "$n" -le 200 ] || printf '  … and %s more\n' "$((n - 200))"
}
source "$ROOT/scripts/lib/verification-lock.sh"
# The relay suite binds the same port ranges in every worktree. Older checkouts
# also take a verification slot, so taking both protects their runs as well.
lock_kind=pregate
if [[ -z $lint && -f modules/web/src/test/js/dashboard-relay-check.test.mjs && " ${PG_2[*]} " == *' :modules:web:check '* ]]; then
  lock_kind=pregate-relay
fi
verification::lock "$lock_kind" "$ROOT" || exit $?
# Lock precedes ALL evidence mutation and work. Children close its descriptor.
LOGDIR="$ROOT/.pregate-logs"
[ ! -L "$LOGDIR" ] && [ ! -L "$LOGDIR/runs" ] || { echo 'Refusing symlinked evidence root' >&2; exit 1; }
mkdir -p "$LOGDIR" || exit 1
if [ -n "$lint" ]; then pregate_lint "$lint"; exit $?; fi
RUN_ID="$(pgres::new_run_id "$LOGDIR")" || exit 1
RUN_DIR="$(pgres::run_dir "$LOGDIR" "$RUN_ID")"
MANIFEST="$RUN_DIR/MANIFEST.txt"
snap=0; prune=0; failed=0; stopped_by=none
pgres::manifest_init "$MANIFEST" "$RUN_ID" "$BASE" "$PG_MB" "${PG_HEAD:0:8}" || snap=1
pgres::prune_runs "$LOGDIR" "$RUN_ID" || prune=1
pgplan::print > "$RUN_DIR/PLAN.txt" || snap=1
for m in "${PG_DEFERRED[@]}"; do
  pgres::manifest_stage "$MANIFEST" "2b-${m#tests/}" deferred 0 "$(pg2b::deferral_reason "$m")" || snap=1
done
[ "$snap" -eq 0 ] && [ "$prune" -eq 0 ] || { failed=1; stopped_by=bookkeeping; }
echo "Pre-gate base=$BASE ($PG_BASE_SOURCE) merge-base=$PG_MB head=$PG_HEAD evidence=$RUN_DIR"
pgplan::print
# Test temp files (#983, DEVELOPMENT.md §9.7), AFTER the lock: empty this checkout's test
# temp root and sweep the shared temp directory (VERIFICATION_TMP_SWEEP: real by default,
# dry-run lists the shared part only). One summary line; a failure never fails the run.
if [ -r "$ROOT/scripts/lib/temp-hygiene.sh" ] && source "$ROOT/scripts/lib/temp-hygiene.sh"; then
  th::step "$ROOT" "$RUN_DIR/temp-hygiene.txt"
else
  echo "temp-hygiene: WARNING scripts/lib/temp-hygiene.sh could not be loaded; nothing removed" >&2
fi
# Numeric 125 preserves the exit-field grammar while meaning NOT RUN, never success.
declare -A exits=([0]=125 [1]=125 [2]=125 [2b]=125 [3]=125 [4]=125)
declare -A logs=([0]=0-deps-scan.log [1]=1-lint.log [2]=2-touched-modules.log [2b]=2b-tests-modules.log [3]=3-guards.log [4]=4-compile-all-tests.log)

joined_tests_ran=0
for stage in "${PG_STAGES[@]}"; do
  if [[ $stage == 2b && $joined_tests_ran == 1 ]]; then
    # Stage 2's process already ran the selected suites. Preserve their results even
    # on a red combined build, before stage 3 can overwrite integration-test XML.
    before="$(pgres::now_ms)" || { snap=1; before="$start"; }
    rc="${exits[2]}"
    exits[2b]="$rc"
    pgplan::command 2b >> "$RUN_DIR/COMMANDS.txt" || snap=1
    printf 'stage=2b disposition=executed exit=%s shared-with=2\n' "$rc" >> "$RUN_DIR/COMMANDS.txt" || snap=1
    printf 'shared-gradle stages=2,2b exit=%s timing=stage-2\n' "$rc" >> "$MANIFEST" || snap=1
    cp -p "$RUN_DIR/stage-2.start" "$RUN_DIR/stage-2b.start" || snap=1
    cp "$LOGDIR/${logs[2]}" "$LOGDIR/${logs[2b]}" || snap=1
    cp "$LOGDIR/${logs[2]}" "$RUN_DIR/${logs[2b]}" || snap=1
    pgres::capture "$ROOT" "$RUN_DIR" 2b executed "$rc" "$LOGDIR/${logs[2]}" "${PG_ROOTS2B[@]}" || snap=1
    if [[ $rc == 0 ]]; then
      for root in "${PG_ROOTS2B[@]}"; do
        task=":${root//\//:}:test"
        reports=("$RUN_DIR/2b/$root/build/test-results/test"/TEST-*.xml)
        if ! awk -v task="$task" '$1 == ">" && $2 == "Task" && $3 == task && (NF == 3 || $4 == "UP-TO-DATE" || $4 == "FROM-CACHE") { seen=1 } END { exit !seen }' "$LOGDIR/${logs[2]}" ||
            [[ ! -f ${reports[0]:-} ]]; then
          echo "Missing selected test evidence for $task in the shared build" >&2
          snap=1
        fi
      done
    fi
    after="$(pgres::now_ms)" || { snap=1; after="$before"; }
    pgres::elapsed "$MANIFEST" 2b "$before" "$after" || snap=1
    echo "  2b executed with stage 2 EXIT=$rc (shared Gradle invocation)"
    continue
  fi
  if [ "$failed" -ne 0 ] && [ "$diagnostic" -eq 0 ]; then
    pgres::manifest_stage "$MANIFEST" "stage-$stage" not-run 125 "reason=after-$stopped_by elapsed_ms=0" || snap=1
    printf 'stage=%s disposition=not-run reason=after-%s\n' "$stage" "$stopped_by" >> "$RUN_DIR/COMMANDS.txt" || snap=1
    echo "  $stage NOT RUN after $stopped_by"
    continue
  fi
  before="$(pgres::now_ms)" || { snap=1; before="$start"; }
  args=(); roots=(); status=executed; rc=0
  if [ "$stage" = 3 ]; then
    # Only this invocation's successful unfiltered module checks can cover guards; buildSrc's
    # unfiltered stage-2 run counts as one (#1004), PG_BUILDSRC being `:buildSrc` only then.
    for m in "${PG_MODULES[@]}" "${PG_BUILDSRC[@]}"; do
      if [ "${exits[2]}" -eq 0 ] && [ "$snap" -eq 0 ] && [ -n "${GUARDS[$m]+x}" ]; then
        classes=(); read -r -a classes <<< "${GUARDS[$m]}"
        if pgres::guards_covered "$RUN_DIR/2" "$m" "${classes[@]}"; then
          rel="${m#:}"
          if printf 'covered module=%s classes=%s stage=2 evidence=2/%s/build/test-results/test\n' \
            "$m" "${GUARDS[$m]}" "${rel//:/\/}" >> "$RUN_DIR/GUARD-COVERAGE.txt"; then
            PG_COVERED[$m]=1
          else snap=1; fi
        fi
      fi
    done
    pgplan::guard_args
  fi
  pgplan::args "$stage" args
  case "$stage" in 2) roots=("${PG_ROOTS2[@]}") ;; 2b) roots=("${PG_ROOTS2B[@]}") ;; 3) roots=("${PG_ROOTS3[@]}") ;; esac
  pgplan::command "$stage" "${args[@]}" >> "$RUN_DIR/COMMANDS.txt" || snap=1
  # Do not launch after an accounting failure even if the preceding test was green.
  if [ "$snap" -ne 0 ] && [ "$diagnostic" -eq 0 ]; then
    status=not-run; rc=125
  elif [ "${#args[@]}" -eq 0 ]; then
    status=skipped
    [ "$stage" != 3 ] || status=covered
  else
    if [ "$stage" = 2 ]; then
      for m in "${PG_MODULES[@]}"; do
        rm -f "modules/${m##*:}/build/reports/kover/report.xml" || snap=1
      done
    fi
    if [ "$snap" -eq 0 ] || [ "$diagnostic" -eq 1 ]; then
      # The step's start marker: a HotSpot report not older than it is this step's (#773).
      : > "$RUN_DIR/stage-$stage.start" || snap=1
      if [ "$stage" = 0 ]; then
        "${args[@]}" 9>&- 10>&- 11>&- > "$LOGDIR/${logs[$stage]}" 2>&1; rc=$?
      else
        ./gradlew "${args[@]}" 9>&- 10>&- 11>&- > "$LOGDIR/${logs[$stage]}" 2>&1; rc=$?
        if [[ $stage == 2 && $PG_JOIN_TESTS == 1 ]]; then joined_tests_ran=1; fi
      fi
      # Preserve the actual stage log before any later stage or invocation overwrites it.
      cp "$LOGDIR/${logs[$stage]}" "$RUN_DIR/${logs[$stage]}" || snap=1
    else
      status=not-run; rc=125
    fi
  fi
  exits[$stage]="$rc"
  # rc decides the stage's failure; for stage 0 the gate's exit contract maps it first.
  fail_rc="$rc"
  if [ "$status" = executed ] && [[ "$stage" == 2 || "$stage" == 2b || "$stage" == 3 ]]; then
    pgres::capture "$ROOT" "$RUN_DIR" "$stage" executed "$rc" "$LOGDIR/${logs[$stage]}" "${roots[@]}" || snap=1
  else
    reason=modules-none
    [ "$status" != executed ] || reason=completed
    [ "$status" != covered ] || reason=covered-by-stage-2
    [ "$status" != not-run ] || reason=bookkeeping-failure
    if [ "$stage" = 0 ]; then
      # scripts/vuln-scan.sh's EXIT CONTRACT, mapped exactly as gate.sh maps it.
      if [ "$status" = skipped ]; then
        reason=no-dependency-change
        echo "  0 deps-scan skipped — no dependency file changed (no gradle.lockfile, gradle/libs.versions.toml or gradle/verification-metadata.xml in the diff)"
      elif [ "$status" = executed ]; then
        case "$rc" in
          0) echo "  0 deps-scan PASS — no known vulnerabilities in the committed lockfiles" ;;
          1) reason=findings
             echo "  0 deps-scan FAIL — known vulnerabilities; the OSV table is in the stage log: $RUN_DIR/${logs[0]}" ;;
          "$SCAN_EXIT_OFFLINE")
             # Fail-soft BY DESIGN, as in Gate A: the verdict line carries scan=200, which
             # reads "scan not done here" — never a clean result.
             status=skipped; reason=offline; fail_rc=0
             echo "  0 deps-scan !! SKIPPED — offline (fail-soft by design; NOT a clean result; log: $RUN_DIR/${logs[0]})"
             grep -F 'WARNING' "$LOGDIR/${logs[0]}" | sed 's/^/      /' ;;
          *) reason=no-verdict
             echo "  0 deps-scan FAIL — no verdict: scanner error or broken environment (exit $rc; never a pass)" ;;
        esac
      fi
    fi
    pgres::manifest_stage "$MANIFEST" "stage-$stage" "$status" "$rc" "reason=$reason" || snap=1
  fi
  if [ "$stage" = 2 ] && [ "$status" = executed ]; then
    # Coverage floors are still enforced by check; report each number and preserve XML.
    for m in "${PG_MODULES[@]}"; do
      xml="modules/${m##*:}/build/reports/kover/report.xml"
      floor="$(sed -nE "s/.*\"$m\" to ([0-9]+).*/\1/p" buildSrc/src/main/kotlin/CommonConventionsPlugin.kt)"
      if [ -f "$xml" ]; then
        mkdir -p "$RUN_DIR/2/coverage" || snap=1
        cp "$xml" "$RUN_DIR/2/coverage/${m##*:}.xml" || snap=1
        pgres::coverage_report "$xml" "$m" "${floor:-none}" || snap=1
      else echo "  $m: no coverage report, floor ${floor:-none}"; fi
    done
  fi
  after="$(pgres::now_ms)" || { snap=1; after="$before"; }
  pgres::elapsed "$MANIFEST" "$stage" "$before" "$after" || snap=1
  printf 'stage=%s disposition=%s exit=%s\n' "$stage" "$status" "$rc" >> "$RUN_DIR/COMMANDS.txt" || snap=1
  echo "  $stage $status EXIT=$rc elapsed_ms=$((after - before))"
  if [ "$fail_rc" -ne 0 ] || [ "$snap" -ne 0 ]; then
    failed=1; stopped_by="$stage"
    if [ "$status" = executed ]; then
      # A test worker HotSpot killed is a crash, not a test failure: name its report (#773).
      if [ "$stage" != 0 ]; then
        crash="$(gate_crash_explain "$LOGDIR/${logs[$stage]}" "$RUN_DIR/stage-$stage.start" "$ROOT")"
        if [ -n "$crash" ]; then
          printf '%s\n' "$crash" | sed 's/^/    /'
          printf '%s\n' "$crash" > "$RUN_DIR/stage-$stage.crash-reports.txt" || snap=1
        fi
      fi
      tail -n 24 "$LOGDIR/${logs[$stage]}"
    fi
  fi
done
finish="$(pgres::now_ms)" || { snap=1; finish="$start"; }
pgres::elapsed "$MANIFEST" total "$start" "$finish" || snap=1
outcome=FAIL
[ "$failed" -eq 0 ] && [ "$snap" -eq 0 ] && [ "$prune" -eq 0 ] && outcome=PASS
# Final manifest write is mandatory too. It must precede any PASS publication.
if ! pgres::manifest_verdict "$MANIFEST" "$outcome" "$RUN_ID"; then snap=1; outcome=FAIL; fi
line="PRE-GATE $outcome base=$BASE merge-base=${PG_MB:0:8} head=${PG_HEAD:0:8} at=$(date -u '+%Y-%m-%dT%H:%M:%SZ') scan=${exits[0]} lint=${exits[1]} mod=${exits[2]} t2b=${exits[2b]} grd=${exits[3]} cmp=${exits[4]} snap=$snap prune=$prune run=$RUN_ID deferred=${PG_DEFERRED[*]:-none} elapsed_ms=$((finish - start)) diagnostic=$diagnostic"
if ! printf '%s\n' "$line" >> "$LOGDIR/0-verdict.log"; then
  pgres::manifest_verdict "$MANIFEST" FAIL "$RUN_ID" || true
  echo 'PRE-GATE FAIL: cannot append verdict' >&2; exit 1
fi
printf '%s\n' "$line"
[ "$outcome" = PASS ]
