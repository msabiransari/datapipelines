#!/usr/bin/env bash
# scripts/lib/gate-stages.sh — stage classifiers for scripts/gate.sh, SOURCED,
# not executed (same pattern as lib/scan-tools.sh).
#
# Why a lib (018/F1+F2): the buildSrc stage's verdict branches lived inline in
# gate.sh and were judged by reading, not execution — and the offline fail-soft
# skip's console-log grep could never fire for its own scenario: with Gradle's
# default SHORT exception format, the TestKit probes' resolution failure text
# surfaces only inside the JUnit failure MESSAGES, which SHORT never prints.
# Extracted here so every branch is mechanically drivable by fixtures: a
# branch that was not driven is a claim, not a fix.

# The crash signatures actually observed on this project. A crash is not a test failure:
# it is "no verdict", and reporting it as either pass or fail is the mistake gate_crashed
# detects (gate.sh rule 2). The STRONG two are Gradle's own words for a dead worker or
# daemon and always mean crash. The WEAK three are exception names a test can print too —
# a test whose HTTP client throws EOFException fails with that name in Gradle's FAILED
# block — so each is a crash only when no test reported it (#132, gate_crashed below).
GATE_CRASH_STRONG='finished with non-zero exit value|Gradle build daemon disappeared'
GATE_CRASH_WEAK=(NoSuchFileException EOFException OutOfMemoryError)
# Known lines that carry a weak token and are no evidence of a crash (#1173, DEVELOPMENT.md §9.4).
# One extended regex per entry, anchored at the line's first character AND its last, matching ONE
# whole line; a matching line is left out of every signature read below, and nothing else is. A
# new entry needs the line read from a kept log and a case in scripts/pregate-safety-test.sh.
#   - The script sandbox's retained-size thread refusing at its bounded heap, printed on stderr at
#     column 1 by :modules:scripting:breachSuite. Read 2026-12-01 in the store's kept gate logs: 12
#     builds print it, 9 of them BUILD SUCCESSFUL. Only the sandbox and thread numbers vary.
GATE_CRASH_IGNORED_LINES=(
  '^Exception in thread "Sandbox \[[0-9]+\] Retained Size Computation Thread-[0-9]+" java\.lang\.OutOfMemoryError: Garbage-collected heap size exceeded\. Consider increasing the maximum Java heap size, for example with '"'"'-Xmx'"'"'\.$'
)
GATE_CRASH_ANY="NoSuchFileException|EOFException|OutOfMemoryError|$GATE_CRASH_STRONG"
GATE_CRASH_WORD_RE='(NoSuchFileException|EOFException|OutOfMemoryError)[^ ]*'

# gate_crash_ignored_text <log> — prints the log's lines that GATE_CRASH_IGNORED_LINES matches.
# Exits 0 only when the scan completed (its grep ended 0 or 1); otherwise prints nothing and
# exits 1. grep and shell builtins only (C10), and no pipe: a count on the right of one hides
# the scan's own exit status (C38).
gate_crash_ignored_text() {
  local log="${1:-}" ign out st
  ign="$(IFS='|'; printf '%s' "${GATE_CRASH_IGNORED_LINES[*]:-}")"
  [ -n "$ign" ] || return 0
  out="$(grep -E -- "$ign" "$log" 2>/dev/null)"; st=$?
  [ "$st" -le 1 ] || return 1
  [ -z "$out" ] || printf '%s\n' "$out"
}

# gate_crash_count <-E|-F> <pattern> [<file>] — prints grep's count of the lines that carry the
# pattern (of stdin when no file is named). Exits 1, printing nothing, when the grep ended above 1
# or printed something that is not a number.
gate_crash_count() {
  local n st
  if [ $# -ge 3 ]; then n="$(grep -c "$1" -- "$2" "$3" 2>/dev/null)"; st=$?
  else n="$(grep -c "$1" -- "$2" 2>/dev/null)"; st=$?; fi
  [ "$st" -le 1 ] || return 1
  case "${n:-x}" in *[!0-9]*) return 1 ;; esac
  echo "$n"
}

# gate_crash_read <log> — THE read that leaves the known lines out: whole, or not at all. Prints
# one line of numbers: how many known lines it left out, then how many of the OTHER lines carry a
# signature — any of the five, a strong one, then each weak token in GATE_CRASH_WEAK's order.
# Exits 1, printing nothing, when ANY step failed: the scan, a count, a count that is not a
# number, more signatures on the known lines than in the whole log. The caller then reads the
# raw log for EVERYTHING and leaves nothing out — a verdict is never made on a half-filtered log
# (C42, C43, C47).
gate_crash_read() {
  local log="${1:-}" ignored line left=0 spec all skipped out
  ignored="$(gate_crash_ignored_text "$log")" || return 1
  if [ -n "$ignored" ]; then while IFS= read -r line; do left=$((left + 1)); done <<< "$ignored"; fi
  out="$left"
  for spec in "-E:$GATE_CRASH_ANY" "-E:$GATE_CRASH_STRONG" "${GATE_CRASH_WEAK[@]/#/-F:}"; do
    all="$(gate_crash_count "${spec%%:*}" "${spec#*:}" "$log")" || return 1
    skipped=0
    [ -z "$ignored" ] || skipped="$(gate_crash_count "${spec%%:*}" "${spec#*:}" <<< "$ignored")" || return 1
    [ "$skipped" -le "$all" ] || return 1
    out="$out $(( all - skipped ))"
  done
  echo "$out"
}

# gate_crash_rule <log> [<since-file> <root>...] — the rule of gate_crashed, decided now on ONE
# read. Prints `<crash|reported> <n>`: the class, and how many known lines that verdict left out.
# gate_crash_read decides when it completes. When it does not, the rule of before #1173 decides
# on the raw log — every signature by presence, a result file still explaining a weak token —
# and n is 0. Every test below is written so that a number it cannot read counts as a signature.
gate_crash_rule() {
  local log="${1:-}" since="${2:-}" nargs=$# counts='' tok i=3
  local -a c=()
  [ $# -lt 2 ] || shift 2
  if counts="$(gate_crash_read "$log")"; then read -r -a c <<< "$counts"; fi
  if [ "${#c[@]}" -eq $(( 3 + ${#GATE_CRASH_WEAK[@]} )) ]; then
    if [ "${c[1]}" -le 0 ] 2>/dev/null; then echo "reported ${c[0]}"; return 0; fi
    [ "$nargs" -ge 3 ] || { echo "crash ${c[0]}"; return 0; }
    [ "${c[2]}" -le 0 ] 2>/dev/null || { echo "crash ${c[0]}"; return 0; }
    for tok in "${GATE_CRASH_WEAK[@]}"; do
      i=$((i + 1))
      [ "${c[$((i - 1))]}" -le 0 ] 2>/dev/null && continue
      gate_test_reported "$tok" "$since" "$@" || { echo "crash ${c[0]}"; return 0; }
    done
    echo "reported ${c[0]}"; return 0
  fi
  grep -qE -- "$GATE_CRASH_ANY" "$log" 2>/dev/null || { echo 'reported 0'; return 0; }
  [ "$nargs" -ge 3 ] || { echo 'crash 0'; return 0; }
  ! grep -qE -- "$GATE_CRASH_STRONG" "$log" 2>/dev/null || { echo 'crash 0'; return 0; }
  for tok in "${GATE_CRASH_WEAK[@]}"; do
    grep -qF -- "$tok" "$log" 2>/dev/null || continue
    gate_test_reported "$tok" "$since" "$@" || { echo 'crash 0'; return 0; }
  done
  echo 'reported 0'
}

# gate_crash_ignored <log> — prints how many known lines the step's crash verdict left out.
#   <log>.crashclass a non-empty regular file → the number stored with it (<log>.crashleftout, written by
#     gate_after_invocation with the class): the summary reports the verdict that WAS made and
#     never rereads the log to guess how (C41, C44). A class with no number beside it, or with
#     something that is not a number — every record written before #1173 — left nothing out: 0.
#   no stored class → the read of now, the same gate_crash_read a verdict of now is made on
#     (0 when it does not complete). A number with no class beside it is read by nobody.
gate_crash_ignored() {
  local log="${1:-}" n=0 counts
  if [ -f "$log.crashclass" ] && [ -s "$log.crashclass" ]; then
    if [ -f "$log.crashleftout" ]; then IFS= read -r n < "$log.crashleftout" || :; fi
    case "${n:-x}" in *[!0-9]*) n=0 ;; esac
  elif counts="$(gate_crash_read "$log")"; then
    n="${counts%% *}"
  fi
  echo "${n:-0}"
}

# gate_crash_word <log> — prints the first weak word the summary shows. The verdict left nothing
# out → from the raw log. It left known lines out → from the other lines, and NOTHING when those
# cannot be read now: a crash label never quotes a line its verdict left out (C31, C46).
gate_crash_word() {
  local log="${1:-}" ign counted st
  ign="$(IFS='|'; printf '%s' "${GATE_CRASH_IGNORED_LINES[*]:-}")"
  if [ -n "$ign" ] && [ "$(gate_crash_ignored "$log")" -gt 0 ]; then
    counted="$(grep -v -E -- "$ign" "$log" 2>/dev/null)"; st=$?
    [ "$st" -le 1 ] || return 1
    grep -m1 -oE -- "$GATE_CRASH_WORD_RE" <<< "$counted" 2>/dev/null
    return
  fi
  grep -m1 -oE -- "$GATE_CRASH_WORD_RE" "$log" 2>/dev/null
}

# gate_crash_note <log> — the summary's line under a failed step whose crash read left lines out.
gate_crash_note() {
  local n; n="$(gate_crash_ignored "${1:-}")"
  [ "${n:-0}" -le 0 ] || echo "left out of the crash read: $n known line(s) — DEVELOPMENT.md §9.4"
  return 0
}

# The integration-suite fork decision (#974): the exclusive gate picks its own
# -Pdp.test.forks.e2e= for :tests:integration-tests. Four forks need memory — the floor
# below refuses the upgrade when MemAvailable at the gate's start cannot hold the run.
# Default floor: the gate's own measured peak footprint (#974 run 2026-11-13T21:07:58Z,
# PASS at four forks): peak summed java RSS 21822 MiB + containers 2261 MiB = 24083 MiB.
# The brief's 1.5x formula (36124 -> 36 GB) refuses the machine the run was measured on —
# its quiet start had MemAvailable 28530 MiB — so it would never fire here; the owner set
# the default to the measured footprint (2026-11-13): a quiet box admits four forks, a
# busy one runs the repository default with a header line saying so. A machine with
# far more memory gets the wide tier (#1165, the last block of this file).
GATE_E2E_FORKS_DEFAULT=4
GATE_E2E_MEM_FLOOR_DEFAULT_MB=24576

# gate_crash_signature <log> — exit 0 iff the log carries any of the five signatures on a line
# GATE_CRASH_IGNORED_LINES does not leave out: read now by gate_crash_read, and by presence on
# the raw log when that read does not complete — a signature is there until a whole read says
# it is not.
gate_crash_signature() {
  local counts
  if counts="$(gate_crash_read "${1:-}")"; then
    counts="${counts#* }"
    ! [ "${counts%% *}" -le 0 ] 2>/dev/null
  else
    grep -qE -- "$GATE_CRASH_ANY" "${1:-}" 2>/dev/null
  fi
}

# gate_test_reported <token> <since-file> <root>... — exit 0 iff a JUnit result file
# (TEST-*.xml directly under a root, under <root>/build/test-results/*/, or under
# <module>/build/test-results/*/ at any depth below the root, never inside build/, src/,
# node_modules/ or a dot-directory) that is NOT OLDER than <since-file> (equal mtime counts,
# as in gate_crash_reports), is a regular file, parses, and holds a <failure> or <error>
# whose message attribute or text contains <token>. A missing marker, no root, a missing
# python3 or an unparseable file is not evidence (exit 1): the caller then calls it a crash.
gate_test_reported() {
  local token="${1:-}" since="${2:-}"
  [ -n "$token" ] && [ -f "$since" ] && [ $# -ge 3 ] || return 1
  shift 2
  command -v python3 > /dev/null 2>&1 || return 1
  python3 - "$token" "$since" "$@" <<'PY' 2>/dev/null
import glob, os, sys
import xml.etree.ElementTree as ET

token, since, roots = sys.argv[1], sys.argv[2], sys.argv[3:]
marker = os.stat(since).st_mtime_ns

def candidates(root):
    yield from glob.glob(os.path.join(glob.escape(root), "TEST-*.xml"))
    for here, dirs, _ in os.walk(root):
        results = os.path.join(here, "build", "test-results")
        if os.path.isdir(results):
            yield from glob.glob(os.path.join(glob.escape(results), "*", "TEST-*.xml"))
        dirs[:] = [d for d in dirs if d not in ("build", "src", "node_modules") and not d.startswith(".")]

for root in roots:
    if not root:
        continue
    for f in candidates(root):
        try:
            if os.path.islink(f) or not os.path.isfile(f) or os.stat(f).st_mtime_ns < marker:
                continue
            tree = ET.parse(f).getroot()
        except (OSError, ET.ParseError):
            continue
        for tc in tree.iter("testcase"):
            for kind in ("failure", "error"):
                for bad in tc.findall(kind):
                    if token in (bad.get("message") or "") or token in (bad.text or ""):
                        sys.exit(0)
sys.exit(1)
PY
}

# gate_crashed <log> [<since-file> <root>...] — exit 0 iff the failed step is a tooling crash.
#   <log>.crashclass non-empty → its word decides (`reported` = not a crash, anything else =
#     crash). gate.sh writes it right after each invocation (gate_after_invocation), because
#     its three build cycles run back to back into the same result directories before any is
#     classified: the next run replaces the XML that would excuse, or a newer XML would
#     falsely excuse, an earlier log.
#   no stored class, <log> alone → the whole-log matcher of old: any signature is a crash.
#   no stored class, marker and roots → the rule, decided now (sound only when nothing ran
#     since the step: pregate, the buildSrc stage's own results directory): a strong
#     signature is a crash; so is each weak token that no fresh failed JUnit XML under the
#     roots carries (gate_test_reported); a log carrying no signature is not a crash.
#   The rule is decided on ONE read (gate_crash_rule, #1173): the read that leaves the lines of
#   GATE_CRASH_IGNORED_LINES out — a known line is no signature, with or without a result
#   file — or, when any part of that read fails, the raw log for the whole verdict.
gate_crashed() {
  local log="${1:-}" cls=''
  if [ -f "$log.crashclass" ] && [ -s "$log.crashclass" ]; then
    IFS= read -r cls < "$log.crashclass" || :
    [ "$cls" != reported ]
    return
  fi
  cls="$(gate_crash_rule "$@")"
  [ "${cls%% *}" != reported ]
}

# gate_preserve_failed_tap <log> <since-file> <root>... — archives fresh Node TAP reports produced
# during a failed Gradle invocation into <log>.tap/<module>/<suite>/<file> right after the step
# finishes, before a follow-on incremental build (resetTapDirectory) or next-cycle clean wipes them.
# Regular non-symlink files NOT OLDER than <since-file> only; creates <log>.tap only when at least
# one fresh report exists. Best-effort and always exits 0.
gate_preserve_failed_tap() {
  local log="${1:-}" since="${2:-}" root f rel mod rest dest cur seg symlinked
  local -a parts=()
  [ -n "$log" ] && [ -f "$since" ] && [ ! -L "$log.tap" ] || return 0
  [ ! -e "$log.tap" ] || [ -d "$log.tap" ] || return 0
  shift 2
  for root in "$@"; do
    [ -n "$root" ] && [ -d "$root" ] && [ ! -L "$root" ] || continue
    for f in "$root"/*/build/editor-js-test*/*.tap "$root"/*/build/tmp/jsRenderedTest/tap.log; do
      [ -f "$f" ] && [ ! -L "$f" ] || continue
      [ ! "$f" -ot "$since" ] || continue
      rel="${f#"$root"/}"
      IFS=/ read -r -a parts <<< "$rel"
      cur="$root"
      symlinked=0
      for seg in "${parts[@]}"; do
        cur="$cur/$seg"
        if [ -L "$cur" ]; then symlinked=1; break; fi
      done
      [ "$symlinked" -eq 0 ] || continue
      mod="${rel%%/*}"
      rest="${rel#*/build/}"
      case "$rest" in *-failed/*) continue ;; esac
      dest="$log.tap/$mod/$rest"
      mkdir -p -- "${dest%/*}" 2> /dev/null && cp -p -- "$f" "$dest" 2> /dev/null || :
    done
  done
  return 0
}

# gate_after_invocation <rc> <log> <root>... — gate.sh's run() calls it right after each
# Gradle invocation, before the next one starts: drops a stale <log>.crashclass,
# <log>.crashleftout and <log>.tap and, when <rc> is not 0, archives fresh TAP reports into
# <log>.tap and stores the step's class in the first — `crash` or
# `reported` (not a crash: no signature, or every weak token a test reported) — from the rule
# with <log>.started as the marker, and in the second how many known lines that verdict left
# out (0 when it was made on the raw log), which the summary reads back (gate_crash_ignored).
# The number is written first and the class last: a class is never on disk without the number
# of its own verdict. Prints nothing and always exits 0; a failed write leaves no class, so
# gate_crashed falls back to the fail-closed whole-log matcher.
gate_after_invocation() {
  local rc="${1:-}" log="${2:-}" verdict cls=crash left tmp
  [ -n "$log" ] || return 0
  # Paths must be clear before mv/mkdir, which treat an existing directory or symlink differently.
  rm -f "$log.crashclass" "$log.crashleftout" 2> /dev/null || return 0
  rm -rf -- "$log.tap" 2> /dev/null || :
  [ "$rc" != 0 ] || return 0
  shift 2
  gate_preserve_failed_tap "$log" "$log.started" "$@" || :
  verdict="$(gate_crash_rule "$log" "$log.started" "$@")"
  case "$verdict" in 'reported '*) cls=reported ;; esac
  left="${verdict##* }"
  case "${left:-x}" in *[!0-9]*) left=0 ;; esac
  tmp="$log.crashclass.$$"
  { printf '%s\n' "$left" > "$tmp" && mv -f "$tmp" "$log.crashleftout" \
    && printf '%s\n' "$cls" > "$tmp" && mv -f "$tmp" "$log.crashclass"; } 2> /dev/null \
    || rm -f "$tmp" "$log.crashleftout" 2> /dev/null || :
  return 0
}

# ---- HotSpot error reports of crashed test JVMs (#773, DEVELOPMENT.md §9.4) ----------------
# Since #685 every test JVM of a project applying the conventions carries
# -XX:ErrorFile=<module>/build/hs_err/hs_err_pid%p.log, so a worker HotSpot's own handler
# kills (exit value 134) leaves its report there. These two functions are the ONE
# definition both scripts/gate.sh and scripts/pregate.sh call (pregate sources this lib).

# A report line is printed, never the report: it also carries the environment variables
# and the command line. Bounded to printable ASCII and 240 columns.
gate_crash_line() {
  printf '%s' "$1" | LC_ALL=C tr -cd '\11\40-\176' | cut -c1-240
}

# gate_crash_reports <since-file> <root> — prints, for every
# <root>/modules/*/build/hs_err/hs_err_pid*.log and <root>/tests/*/build/hs_err/hs_err_pid*.log
# NOT OLDER than <since-file> (the step's own start marker, created immediately before the
# step ran), the module, the report path, the first `#  SIG…` / `#  Internal Error` /
# `#  EXCEPTION_…` line and the line after `# Problematic frame:` — those lines only.
# `! -ot` admits an EQUAL mtime on purpose: the kernel stamps files from a coarse clock, so
# a marker and a report written in the same tick carry the same mtime, which `find -newer`
# (strictly newer) would drop. Reports older than the marker are counted, never attributed,
# and never deleted (CI's gate-reports artifact and a human may still want them). Prints
# nothing when there are none. Exit 0 iff at least one report is this step's.
gate_crash_reports() {
  local since="$1" root="$2" f rel module sig frame new=0 old=0
  if [ ! -f "$since" ]; then
    echo "crash reports: the step's start marker $since is missing — no report attributed"
    return 1
  fi
  for f in "$root"/modules/*/build/hs_err/hs_err_pid*.log "$root"/tests/*/build/hs_err/hs_err_pid*.log; do
    [ -f "$f" ] && [ ! -L "$f" ] || continue
    if [ "$f" -ot "$since" ]; then old=$((old + 1)); continue; fi
    new=$((new + 1))
    rel="${f#"$root"/}"
    module="${rel#*/}"; module="${module%%/*}"
    sig="$(grep -m1 -E '^#  (SIG[A-Z]+|Internal Error|EXCEPTION_)' "$f")"
    frame="$(grep -m1 -A1 -F '# Problematic frame:' "$f" | sed -n 2p)"
    echo "crash report  module=$(gate_crash_line "$module")  path=$(gate_crash_line "$rel")"
    echo "  $(gate_crash_line "${sig:-(no signal line in the report)}")"
    echo "  $(gate_crash_line "${frame:-(no Problematic frame line in the report)}")"
  done
  [ "$old" -eq 0 ] || echo "older reports exist, not from this step: $old"
  [ "$new" -gt 0 ]
}

# gate_crash_explain <step-log> <since-file> <root> — what a failed step prints about a
# crashed test worker: "CRASHED, not a test failure" when Gradle reports a worker's
# non-zero exit value, the step's reports (gate_crash_reports), and — when the log carries a
# crash signature but no report is the step's — why none exists. A step with no crash
# signature and no report prints nothing (besides the older-reports count, when any exist).
gate_crash_explain() {
  local log="$1" since="$2" root="$3" worker code
  worker="$(grep -m1 -oE 'finished with non-zero exit value [0-9]+' "$log" 2>/dev/null)"
  code="${worker##* }"
  [ -z "$worker" ] || echo "a test worker CRASHED (exit value $code) — not a test failure (see DEVELOPMENT.md §9.4)"
  gate_crash_reports "$since" "$root" && return 0
  if [ -n "$worker" ]; then
    case "$code" in
      139) echo "no HotSpot report — an unhandled SIGSEGV (exit 139) leaves none; DEVELOPMENT.md §9.4" ;;
      134) echo "no HotSpot report — exit 134 is HotSpot's own abort, which writes one under build/hs_err only for a module applying the conventions' -XX:ErrorFile (else the JVM's working directory); DEVELOPMENT.md §9.4" ;;
      *) echo "no HotSpot report — only HotSpot's own abort (exit 134) writes one; exit $code is $([ "$code" -gt 128 ] && echo "signal $((code - 128))" || echo "the worker's own exit status"); DEVELOPMENT.md §9.4" ;;
    esac
  elif gate_crashed "$log" "$since" "$root/modules" "$root/tests" "$root/buildSrc"; then
    echo "no HotSpot report — the crash signature in the log is not a test-JVM abort (daemon, memory or file store); DEVELOPMENT.md §9.4"
  fi
  return 0
}

# gate_buildsrc_resolution_failed <log> <results-dir> — true when the stage
# hit a dependency-resolution failure, evidenced in the CONSOLE LOG or in the
# JUnit XML results under <results-dir> (018/F1: Gradle's default SHORT
# exception format prints only the exception class at the failure site — the
# message, where the TestKit probes' resolution errors live
# (AssertionFailedError / UnexpectedBuildFailure message text), is carried by
# the XML. A cold TestKit cache on an offline laptop produces exactly that
# shape; the old log-only grep saw a "genuine failure" instead of the skip it
# was written to grant.)
gate_buildsrc_resolution_failed() {
  local log="$1" results="$2"
  grep -qE 'Could not resolve|Could not GET|Could not HEAD' "$log" 2>/dev/null && return 0
  ls "$results"/TEST-*.xml > /dev/null 2>&1 || return 1
  grep -qE 'Could not resolve|Could not GET|Could not HEAD' "$results"/TEST-*.xml 2>/dev/null
}

# gate_buildsrc_genuine_failures <results-dir> — prints the count of failed
# test cases whose failure text carries NO resolution-error evidence. The
# fail-soft skip must not fire when even one test failed for a real reason
# (018/F2: offline + a genuine guard red is a red gate, and a log that merely
# HAPPENS to contain "Could not resolve" must not paint over it).
#   no results dir      → 0  (tests never ran: resolution failed earlier)
#   unparseable XML     → skipped (half-written results from a crash are not
#                         evidence of a verdict either way)
#   python3 unavailable → 1  (cannot analyze → refuse to skip; fail-soft is
#                         earned by inspection, not assumed)
gate_buildsrc_genuine_failures() {
  local dir="$1"
  [ -d "$dir" ] || { echo 0; return 0; }
  command -v python3 > /dev/null 2>&1 || { echo 1; return 0; }
  python3 - "$dir" <<'PY' || echo 1
import glob, re, sys
import xml.etree.ElementTree as ET

pat = re.compile(r"Could not resolve|Could not GET|Could not HEAD")
genuine = 0
for f in sorted(glob.glob(sys.argv[1] + "/TEST-*.xml")):
    try:
        root = ET.parse(f).getroot()
    except ET.ParseError:
        continue
    for tc in root.iter("testcase"):
        for kind in ("failure", "error"):
            for bad in tc.findall(kind):
                text = " ".join(x for x in (bad.get("message"), bad.text) if x)
                if not pat.search(text):
                    genuine += 1
print(genuine)
PY
}

# gate_classify_buildsrc <rc> <log> <results-dir> <net-verdict> — prints
# exactly one of: pass | crash | skip | fail. The branch ORDER is the
# contract (018/F2): a tooling crash classifies before anything else (an
# OOM/daemon death is "no verdict, re-run" even when the same log also holds
# resolution errors; gate_crashed with <log>.started and <results-dir>, so a
# crash word a fresh failed JUnit XML carries is not one, #132); a log that
# carries a crash signature but is NOT a crash (a test reported the word)
# fails next and never reaches the skip — the resolution-only filter below
# would otherwise discount a failure such as "Could not GET resource:
# java.io.EOFException", which was `crash` (counted) before #132; the skip
# is earned ONLY when the preflight says offline AND resolution failed (log
# or JUnit XML) AND no test failed for a non-resolution reason; everything
# else fails loudly — including a resolution failure on any other preflight
# verdict (online-but-unreachable fails, never silently skips; consistent
# with vuln-scan).
gate_classify_buildsrc() {
  local rc="$1" log="$2" results="$3" net="$4"
  if [ "$rc" -eq 0 ]; then
    echo pass
  elif gate_crashed "$log" "$log.started" "$results"; then
    echo crash
  elif gate_crash_signature "$log"; then
    echo fail
  elif [ "$net" = "offline" ] \
    && gate_buildsrc_resolution_failed "$log" "$results" \
    && [ "$(gate_buildsrc_genuine_failures "$results")" -eq 0 ]; then
    echo skip
  else
    echo fail
  fi
}

# gate_e2e_mem_floor_mb — prints the integration-fork floor in MB; garbage falls back
# to the default with a stderr line (same shape as verification::_mem_floor_mb).
gate_e2e_mem_floor_mb() {
  local raw="${GATE_E2E_MEM_FLOOR_MB-}"
  if [ -z "$raw" ]; then
    printf '%s\n' "$GATE_E2E_MEM_FLOOR_DEFAULT_MB"
  elif [[ "$raw" =~ ^[0-9]{1,9}$ ]]; then
    printf '%s\n' "$((10#$raw))"
  else
    echo "gate: GATE_E2E_MEM_FLOOR_MB='$raw' is not an integer of at most 9 digits; using the default ${GATE_E2E_MEM_FLOOR_DEFAULT_MB} MB" >&2
    printf '%s\n' "$GATE_E2E_MEM_FLOOR_DEFAULT_MB"
  fi
}

# gate_e2e_gb <mb> — whole GB, rounded up (the repo's 1 GB = 1024 MB convention,
# as in verification-lock.sh's floor comment).
gate_e2e_gb() {
  printf '%s\n' "$(( (10#${1:-0} + 1023) / 1024 ))"
}

# gate_e2e_fork_args <mem_available_mb> <floor_mb> <raw_forks> [caller args...] — pure
# decision for the integration-suite fork count (#974). Prints on stdout the ONE Gradle
# argument to append (empty stdout = append nothing) and ALWAYS a stderr header line,
# with a leading space like gate.sh's other header lines. Every branch returns 0: the
# decision never reds the gate.
#   - Caller wins first (#974): any caller arg carrying -Pdp.test.forks.e2e= leaves
#     nothing to append — GATE_GRADLE_ARGS beats the gate's automatic choice.
#   - <raw_forks>: empty means GATE_E2E_FORKS_DEFAULT silently; garbage or below 1
#     falls back to it with ONE stderr line.
#   - <mem_available_mb> unreadable, or below <floor_mb>: nothing appended, the header
#     says why — a short machine gives a slower gate, never a red one.
#   - Otherwise: -Pdp.test.forks.e2e=<forks>.
gate_e2e_fork_args() {
  local mem="$1" floor="$2" raw="$3"
  shift 3
  local arg
  for arg in "$@"; do
    if [[ "$arg" == *-Pdp.test.forks.e2e=* ]]; then
      echo " integration forks: caller-set (GATE_GRADLE_ARGS pins dp.test.forks.e2e)" >&2
      return 0
    fi
  done
  local forks="$GATE_E2E_FORKS_DEFAULT"
  if [ -n "$raw" ]; then
    if [[ "$raw" =~ ^[0-9]{1,9}$ ]] && [ "$((10#$raw))" -ge 1 ]; then
      forks="$((10#$raw))"
    else
      echo "gate: GATE_E2E_FORKS='$raw' is not an integer of at least 1; using the default ${GATE_E2E_FORKS_DEFAULT}" >&2
    fi
  fi
  if [[ ! "$mem" =~ ^[0-9]{1,9}$ ]]; then
    echo " integration forks: repository default (MemAvailable unreadable, floor $(gate_e2e_gb "$floor") GB)" >&2
    return 0
  fi
  if [ "$((10#$mem))" -lt "$((10#$floor))" ]; then
    echo " integration forks: repository default (MemAvailable $(gate_e2e_gb "$mem") GB below floor $(gate_e2e_gb "$floor") GB)" >&2
    return 0
  fi
  echo " integration forks: ${forks} (MemAvailable $(gate_e2e_gb "$mem") GB, floor $(gate_e2e_gb "$floor") GB)" >&2
  printf -- '-Pdp.test.forks.e2e=%s\n' "$forks"
}

# ---- #1165: the wide tier --------------------------------------------------------------
# When MemAvailable at the gate's start holds the measured footprint of the wide run
# (2026-11-29T23:18Z on 21c2572c0, PASS build cycle: highest java + containers line, net
# of what ran before the gate, 45297 MiB -> 45 GB), the exclusive gate also raises the
# ordinary modules' forks and Gradle's workers, and gives the integration suite eight forks.
GATE_WIDE_E2E_FORKS=8
GATE_WIDE_FORKS=6
GATE_WIDE_WORKERS=12
GATE_WIDE_MEM_FLOOR_DEFAULT_MB=46080

# gate_wide_mem_floor_mb — prints the wide tier's floor in MB; garbage falls back to the
# default with one stderr line (the shape of gate_e2e_mem_floor_mb).
gate_wide_mem_floor_mb() {
  local raw="${GATE_WIDE_MEM_FLOOR_MB-}"
  if [ -z "$raw" ]; then
    printf '%s\n' "$GATE_WIDE_MEM_FLOOR_DEFAULT_MB"
  elif [[ "$raw" =~ ^[0-9]{1,9}$ ]]; then
    printf '%s\n' "$((10#$raw))"
  else
    echo "gate: GATE_WIDE_MEM_FLOOR_MB='$raw' is not an integer of at most 9 digits; using the default ${GATE_WIDE_MEM_FLOOR_DEFAULT_MB} MB" >&2
    printf '%s\n' "$GATE_WIDE_MEM_FLOOR_DEFAULT_MB"
  fi
}

# gate_parallel_args <mem_available_mb> <floor_mb> <wide_floor_mb> <raw_forks> [caller args...]
# Pure: prints zero to three Gradle arguments, one per line, and two header lines on stderr.
# The integration line is gate_e2e_fork_args' own; the wide tier only changes the count and
# the floor it is called with. Each caller-set value suppresses only the argument it names.
gate_parallel_args() {
  local mem="$1" floor="$2" wide_floor="$3" raw="$4"; shift 4
  local top="$wide_floor"
  [ "$((10#$floor))" -gt "$((10#$wide_floor))" ] && top="$floor"
  local wide=0
  if [[ "$mem" =~ ^[0-9]{1,9}$ ]] && [ "$((10#$mem))" -ge "$((10#$top))" ]; then wide=1; fi
  if [ "$wide" -eq 1 ] && [ -z "$raw" ]; then
    gate_e2e_fork_args "$mem" "$top" "$GATE_WIDE_E2E_FORKS" "$@"
  else
    gate_e2e_fork_args "$mem" "$floor" "$raw" "$@"
  fi
  if [[ ! "$mem" =~ ^[0-9]{1,9}$ ]]; then
    echo " module forks and workers: repository default (MemAvailable unreadable, floor $(gate_e2e_gb "$top") GB)" >&2
    return 0
  fi
  if [ "$wide" -eq 0 ]; then
    echo " module forks and workers: repository default (MemAvailable $(gate_e2e_gb "$mem") GB below floor $(gate_e2e_gb "$top") GB)" >&2
    return 0
  fi
  local arg forks_word="$GATE_WIDE_FORKS" workers_word="$GATE_WIDE_WORKERS"
  for arg in "$@"; do
    [[ "$arg" == *-Pdp.test.forks=* ]] && forks_word=caller-set
    [[ "$arg" == --max-workers* || "$arg" == *org.gradle.workers.max=* ]] && workers_word=caller-set
  done
  echo " module forks: ${forks_word}, workers: ${workers_word} (MemAvailable $(gate_e2e_gb "$mem") GB, floor $(gate_e2e_gb "$top") GB)" >&2
  [ "$forks_word" = caller-set ] || printf -- '-Pdp.test.forks=%s\n' "$GATE_WIDE_FORKS"
  [ "$workers_word" = caller-set ] || printf -- '--max-workers=%s\n' "$GATE_WIDE_WORKERS"
}
