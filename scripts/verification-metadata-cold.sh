#!/usr/bin/env bash
# verification-metadata-cold.sh — the cold-home runs of DEVELOPMENT.md §6.3 (#695): the writer of
# gradle/verification-metadata.xml, and a prune's inventory and strict replay.
#
#   ./scripts/verification-metadata-cold.sh write       a bump: the four writer passes on an empty home;
#                                                       gradle/verification-metadata.xml keeps what they add
#   ./scripts/verification-metadata-cold.sh inventory   a prune, step 1: empties <components>, runs the same
#                                                       four passes, saves their output as
#                                                       build/verification-prune/inventory.xml and puts the
#                                                       committed file back on every exit and every signal
#                                                       a shell can catch
#   ./scripts/verification-metadata-cold.sh replay      a prune, step 5: the strict replay of the file in the
#                                                       tree on a new empty home and cold TestKit caches
#
# Each mode takes this checkout's verification lock (scripts/lib/verification-lock.sh) BEFORE it
# reads, writes or removes anything, and holds it until the script exits, after the last removal.
# One cold Gradle home at a time, build/verification-cold/<mode>, on disk (never /tmp) and empty
# at the start. Before a home or a TestKit cache is removed, scripts/lib/gradle-home-daemons.py
# stops the Gradle and Kotlin daemons that run from it and confirms nothing else does; a stop it
# cannot confirm removes nothing. Never `./gradlew --stop`: it stops every checkout's daemons.
# It writes and removes only inside the checkout it was started from: that directory must be the
# top of a git checkout, and a path it uses under build/ or buildSrc/build/ that is reached
# through a symbolic link is refused before anything is touched.
#
# Exit: 0 done. 75 the lock refused: nothing was touched, wait and run it again. 2 usage, or a
# refused precondition (not the top of a checkout; a path reached through a link; inventory: a
# tree that is not clean): nothing was touched. 3 inventory: the writer changed a lockfile. Any
# other value is the failing step's own (Gradle's, the daemon helper's, a copy's, a signal's).
# inventory publishes inventory.xml last, after the committed file is back and the home is
# removed: its 75 and 2 leave an earlier run's inventory as it was, any other exit but 0 none.
# Self-test: ./scripts/verification-metadata-cold-test.sh.
set -u
# Assigned here, never read from the environment: no variable can redirect a removal.
VMC_ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd -P)"
VMC_META=gradle/verification-metadata.xml
VMC_COLD=build/verification-cold     # one cold home at a time; on disk under build/, never /tmp
VMC_PRUNE=build/verification-prune   # the prune's staging: committed.xml, emptied.xml, inventory.xml, replay logs
VMC_PROBE_CACHES=(buildSrc/build/tmp/test/work/.gradle-test-kit build/703-probes/gradle-user-home)
VMC_HOME=
VMC_RESTORE=0                        # 1 while the working file may not be the committed one (inventory)

# Seams: the self-test replaces these three after sourcing; nothing in the environment can.
vmc::_lock() {
  # shellcheck source=lib/verification-lock.sh
  source "$VMC_ROOT/scripts/lib/verification-lock.sh" && verification::lock "verification-metadata-$1" "$VMC_ROOT"
}
# The serial flags of the focused recipe (DEVELOPMENT.md §9.4): a cold run holds ONE verification
# slot. The home is set on this one command; 9>&- so no daemon inherits the slot.
vmc::_gradle() {
  GRADLE_USER_HOME="$VMC_HOME" ./gradlew --console=plain --no-parallel --max-workers=1 \
    -Pdp.test.forks=1 -Pdp.test.forks.e2e=1 "$@" 9>&-
}
vmc::_stop_daemons() { python3 -I "$VMC_ROOT/scripts/lib/gradle-home-daemons.py" "$@" 9>&-; }

# The usage text is the header comment above, so the two cannot drift apart.
vmc::_usage() { awk 'NR > 1 && !/^#/ { exit } NR > 1 { sub(/^# ?/, ""); print }' "${BASH_SOURCE[0]}"; }

# The checkout boundary: a path the script writes or removes must BE where its text says. A
# symbolic link at the path or at any directory above it (git status does not show one under an
# ignored build/) would take a write or an `rm -rf` outside the checkout.
vmc::_inside() { # <path relative to the checkout>…: 2 unless each resolves to itself
  local p real
  for p in "$@"; do
    real="$(realpath -m -- "$VMC_ROOT/$p")" || return 2
    [ "$real" = "$VMC_ROOT/$p" ] || {
      echo "verification-metadata-cold: $p is reached through a symbolic link (it is $real): refused" >&2
      return 2; }
  done
}

# A file the script overwrites in place must have one name: writing a hard link changes its other name.
vmc::_one_name() { # <path relative to the checkout>…
  local p
  for p in "$@"; do
    [ ! -f "$VMC_ROOT/$p" ] || [ "$(stat -c %h -- "$VMC_ROOT/$p")" = 1 ] || {
      echo "verification-metadata-cold: $p has a second name (a hard link): refused" >&2; return 2; }
  done
}

# Stops what runs from each directory, then removes them. A stop that is not confirmed removes NOTHING.
vmc::_clean() {
  local d roots=()
  vmc::_inside "$@" || return 1      # asked again at the moment of removal; a mode's own check came first
  for d in "$@"; do roots+=("$VMC_ROOT/$d/"); done
  vmc::_stop_daemons "${roots[@]}" || return $?
  for d in "$@"; do rm -rf -- "${VMC_ROOT:?}/${d:?}" || return $?; done
}

# The four writer passes: `write` and `inventory` run exactly these. The first resolves every
# configuration and alone writes locks; the other three are the documented driver builds.
vmc::_writer() {
  local w=(--write-verification-metadata sha256)
  vmc::_gradle "${w[@]}" --write-locks resolveAndLockAll :buildSrc:resolveAndLockAll help \
    :modules:app:bootJar resolveDependencyVerificationSurface &&
  vmc::_gradle "${w[@]}" -Pmysql :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_gradle "${w[@]}" -Poracle :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_gradle "${w[@]}" -Pmysql -Poracle :modules:app:generateThirdPartyNotices --rerun
}

vmc::_fresh_home() { # <name> [<more directories to clear>…]: stop and remove any leftover home, then an empty one
  VMC_HOME="$VMC_ROOT/$VMC_COLD/$1"
  vmc::_clean "$VMC_COLD" "${@:2}" || return $?
  mkdir -p "$VMC_HOME"
}

vmc::write() {
  local status=0 clean=0
  vmc::_inside "$VMC_META" "$VMC_COLD" || return $?
  vmc::_fresh_home writer || return $?
  vmc::_writer || status=$?
  vmc::_clean "$VMC_COLD" || clean=$?
  [ "$status" -ne 0 ] || status=$clean
  return "$status"
}

# The emptied copy is the committed head through `   <components>`, then the two closing lines.
vmc::_emptied_ok() { # <file>
  grep -q '^   <components>$' "$1" && ! grep -q '<component ' "$1" &&
    [ "$(tail -n 2 "$1" | head -n 1)" = '   </components>' ] &&
    [ "$(tail -n 1 "$1")" = '</verification-metadata>' ]
}

# Puts the committed bytes back; called on every path once the working file was replaced, and by the EXIT trap.
vmc::_restore() {
  [ "$VMC_RESTORE" -eq 1 ] || return 0
  if cp -- "$VMC_PRUNE/committed.xml" "$VMC_META" && git diff --quiet HEAD -- "$VMC_META"; then
    VMC_RESTORE=0; return 0
  fi
  echo "verification-metadata-cold: RESTORE FAILED. Run: git restore --source=HEAD --worktree -- $VMC_META" >&2
  return 1
}

# The EXIT trap of an inventory run, armed before its first write to the staging directory: any
# exit but 0 leaves no inventory (pending or published, this run's or an earlier one's) and the
# committed bytes back. The exit status is not changed here. A second signal (Ctrl-C pressed twice)
# is ignored from here on, by this shell and by the cp it starts, so it cannot cut the restore short.
vmc::_on_exit() {
  local rc=$?
  trap '' HUP INT QUIT PIPE TERM
  [ "$rc" -eq 0 ] || rm -f -- "$VMC_PRUNE/inventory.xml" "$VMC_PRUNE/inventory.xml.part"
  vmc::_restore
}

vmc::inventory() {
  local committed="$VMC_PRUNE/committed.xml" emptied="$VMC_PRUNE/emptied.xml" inventory="$VMC_PRUNE/inventory.xml"
  local pending="$VMC_PRUNE/inventory.xml.part" status=0 rc=0 others
  others="$(git status --porcelain --untracked-files=all)" || return 2
  [ -z "$others" ] || {
    echo "verification-metadata-cold: inventory needs a clean tree (metadata and lockfiles committed):" >&2
    printf '%s\n' "$others" >&2; return 2
  }
  vmc::_inside "$VMC_META" "$VMC_COLD" "$VMC_PRUNE" "$committed" "$emptied" "$inventory" "$pending" || return $?
  vmc::_one_name "$committed" "$VMC_META" || return $?   # both are overwritten in place below
  # Up to here a refusal touched nothing, an earlier run's inventory included. From here the run is
  # this one's: the earlier inventory goes first, and only exit 0 leaves one.
  trap 'vmc::_on_exit' EXIT
  trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 131' QUIT; trap 'exit 141' PIPE; trap 'exit 143' TERM
  # Staging first; the working file is replaced only by a complete, checked emptied copy.
  mkdir -p "$VMC_PRUNE" && rm -f -- "$inventory" "$pending" "$emptied" || return $?
  cp -- "$VMC_META" "$committed" && cmp -s -- "$VMC_META" "$committed" || {
    echo "verification-metadata-cold: no backup of $VMC_META in $committed; nothing was changed" >&2; return 1; }
  { sed -n '1,/^   <components>$/p' "$committed" && tail -n 2 "$committed"; } > "$emptied" || return 1
  vmc::_emptied_ok "$emptied" || {
    echo "verification-metadata-cold: the emptied copy is not the head plus two closing lines; nothing was changed" >&2
    return 1; }
  vmc::_fresh_home writer || return $?
  VMC_RESTORE=1
  cp -- "$emptied" "$VMC_META" || status=$?
  [ "$status" -ne 0 ] || vmc::_writer || status=$?
  if [ "$status" -eq 0 ]; then
    others="$(git status --porcelain --untracked-files=all -- . ":(exclude)$VMC_META")" || status=$?
    if [ -n "$others" ]; then
      echo "verification-metadata-cold: the writer changed more than $VMC_META: the committed locks are not" >&2
      echo "what this tree resolves. No inventory. Read the diff, then restore these paths with git restore:" >&2
      printf '%s\n' "$others" >&2; status=3
    elif [ "$status" -eq 0 ]; then
      cp -- "$VMC_META" "$pending" || status=$?
    fi
  fi
  vmc::_restore || { rc=$?; [ "$status" -ne 0 ] || status=$rc; }
  vmc::_clean "$VMC_COLD" || { rc=$?; [ "$status" -ne 0 ] || status=$rc; }
  # Published last: the committed file is back and the home is gone. The EXIT trap discards the rest.
  [ "$status" -ne 0 ] || mv -- "$pending" "$inventory" || status=$?
  return "$status"
}

vmc::_row() { # <n> <witness regex or -> <gradle arguments…>
  local n="$1" witness="$2" log="$VMC_PRUNE/replay-logs/row-$1.log" e=0; shift 2
  vmc::_gradle "$@" > "$log" 2>&1 || e=$?
  if [ "$e" -eq 0 ] && [ "$witness" != - ] && ! grep -q -E -- "$witness" "$log"; then
    echo "replay row $n: exit 0 but no line matches '$witness': the step did not run" >&2; e=1
  fi
  echo "replay row $n exit=$e log=$log"
  return "$e"
}

# The TestKit probes' recount: test-recount.sh exits 0 whatever it counts, so its line is read here.
vmc::_recount() {
  local log="$VMC_PRUNE/replay-logs/recount.log" e=0
  ./scripts/test-recount.sh buildSrc/build/test-results/test > "$log" 2>&1 9>&- || e=$?
  cat "$log"
  [ "$e" -ne 0 ] || grep -q -E '^files=[1-9][0-9]* .*failures=0 errors=0 .*unreadable=0$' "$log" || {
    echo "replay: buildSrc's test results are not all green (or there are none): $log" >&2; e=1; }
  return "$e"
}

vmc::replay() {
  local status=0 rc=0 before init="$VMC_PRUNE/resolve-all.init.gradle.kts" notices='^Third-party notices: '
  vmc::_inside "$VMC_COLD" "${VMC_PROBE_CACHES[@]}" "$VMC_PRUNE" "$VMC_PRUNE/replay-logs" "$init" || return $?
  vmc::_fresh_home replay "${VMC_PROBE_CACHES[@]}" || return $?
  rm -rf -- "${VMC_ROOT:?}/$VMC_PRUNE/replay-logs" && mkdir -p "$VMC_PRUNE/replay-logs" || return $?
  # buildSrc has no task that resolves all of its configurations without --write-locks.
  # Removed first, so the file is always a new one: an old one is never written through.
  rm -f -- "$init" && cat > "$init" <<'KTS' || return $?
allprojects {
    tasks.register("resolveEveryConfiguration") {
        notCompatibleWithConfigurationCache("resolves at execution time")
        doLast { configurations.filter { it.isCanBeResolved }.forEach { it.resolve() } }
    }
}
KTS
  before="$(sha256sum < "$VMC_META")" || return $?
  # Row 1 is CI's cold-verify surface with the notices walk forced; rows 2-4 the writer's driver
  # builds; rows 5-7 buildSrc's whole graph, its lint tools and its TestKit probes.
  vmc::_row 1 "$notices" help :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun \
    resolveDependencyVerificationSurface &&
  vmc::_row 2 "$notices" -Pmysql :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_row 3 "$notices" -Poracle :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_row 4 "$notices" -Pmysql -Poracle :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_row 5 '^> Task :buildSrc:resolveEveryConfiguration$' -I "$init" :buildSrc:resolveEveryConfiguration &&
  vmc::_row 6 - :buildSrc:ktlintCheck :buildSrc:detekt --rerun-tasks &&
  vmc::_row 7 - :buildSrc:cleanTest :buildSrc:test &&
  vmc::_recount || status=$?
  [ "$(sha256sum < "$VMC_META")" = "$before" ] || {
    echo "verification-metadata-cold: the replay changed $VMC_META; a strict replay writes nothing" >&2
    [ "$status" -ne 0 ] || status=1; }
  vmc::_clean "$VMC_COLD" "${VMC_PROBE_CACHES[@]}" || { rc=$?; [ "$status" -ne 0 ] || status=$rc; }
  return "$status"
}

vmc::main() {
  [ "$#" -eq 1 ] || { vmc::_usage >&2; return 2; }
  case "$1" in write|inventory|replay) ;; *) vmc::_usage >&2; return 2 ;; esac
  # git answers for THIS checkout only: an inherited GIT_DIR or GIT_WORK_TREE would point it elsewhere.
  # shellcheck disable=SC2046
  unset $(git rev-parse --local-env-vars)
  cd "$VMC_ROOT" || return 2
  [ "$(git rev-parse --show-toplevel 2>/dev/null)" = "$VMC_ROOT" ] || {
    echo "verification-metadata-cold: $VMC_ROOT is not the top of a git checkout: refused, nothing was touched" >&2
    return 2; }
  vmc::_lock "$1" || return $?
  "vmc::$1"
}

# Nothing is read from this file after main starts (a running bash script is read incrementally).
if [ "${BASH_SOURCE[0]}" = "$0" ]; then vmc::main "$@"; exit $?; fi
