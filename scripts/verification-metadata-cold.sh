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
#                                                       a shell can catch, unless putting it back fails
#                                                       (RESTORE FAILED, below)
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
# Exit, the same contract in all three modes:
#   0    done. inventory: inventory.xml is this run's output, published last, after the committed
#        file is back and the cold home is removed; no inventory.xml.part is left.
#   2    refused before anything was touched: usage; not the top of a git checkout; the lock could
#        not be set up; a path reached through a symbolic link; a file the run overwrites that is a
#        directory or another non-regular file, or has a second name (a hard link); inventory: a tree
#        that is not clean. An earlier run's inventory.xml is as it was.
#   75   the verification lock refused (busy, or the box is below its memory floor): nothing was
#        touched, an earlier inventory.xml included. Wait and run it again.
#   3    inventory: the writer changed a lockfile. No inventory.xml.
#   129 130 131 141 143   inventory: a HUP, INT, QUIT, PIPE or TERM reached this script (a second
#        signal cannot cut the restore short). No inventory.xml and no pending file.
#   any other value: a step failed after the run was admitted. stderr names the FIRST failing step
#        and its exit: the exit of the command that failed in it (for example a copy, the backup's
#        comparison, a Gradle call, the daemon helper, the restore's check against HEAD), or 1 when
#        one of the script's own checks failed (the emptied copy's shape, a replay row's witness,
#        the recount, a file the replay changed, a path that became a link). The script exits with
#        that status, or with 1 when it is one of the values above (so 2, 75, 3 and the signal
#        values only ever mean what this list says). A later failure (the restore, a cleanup) is
#        reported too, with its own exit, and never replaces the first. inventory: no inventory.xml
#        (an earlier run's included) and no pending file.
# The committed file, in inventory: after 3, a signal value or a failed step it is back, UNLESS
#   stderr carries this line:
#     verification-metadata-cold: RESTORE FAILED. Run: git restore --source=HEAD --worktree -- gradle/verification-metadata.xml
#   Each attempt to put the file back that fails (the copy, or the check against HEAD) prints it.
#   The run tries at its end and again on exit if the file still needs restoration or verification.
#   An early signal can leave only the exit attempt. If verification never succeeds, the working
#   file may still be the emptied copy or the writer's output. A copy can also succeed before
#   its verification fails. The exit stays the first failure's, the signal's or 3.
#   Run the printed command (safe when the file is already back), then check `git status --porcelain`.
#   Review any other paths it lists, including lockfiles after exit 3. No inventory.xml or pending
#   file is left. The next inventory returns 2 while the tree is dirty.
#   A kill that cannot be caught (kill -9) can leave the writer's output in the working file
#   without a recovery message. Type the same command.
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
VMC_STATUS=0                         # the exit of an admitted run: the first failing step's, converted by vmc::_failed
VMC_FIRST=                           # the name of that step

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

# A file the script writes by name must be a plain file or nothing: `cp` into an existing directory
# writes a file INSIDE it, and `rm -f` of a directory fails after the run was admitted.
vmc::_file_or_absent() { # <path relative to the checkout>…
  local p
  for p in "$@"; do
    [ ! -e "$VMC_ROOT/$p" ] || [ -f "$VMC_ROOT/$p" ] || {
      echo "verification-metadata-cold: $p exists and is not a regular file (a directory?): refused, nothing was touched" >&2
      return 2; }
  done
}

# Gradle rewrites the metadata and dependency lockfiles in place on writer runs.
vmc::_writer_outputs() {
  local -a paths=()
  mapfile -d '' -t paths < <(
    git ls-files -z --cached --others --exclude-standard -- ':(glob)**/gradle.lockfile' ':(glob)**/settings-gradle.lockfile'
    printf 'rc=%s\0' "$?")
  if [ "${#paths[@]}" -eq 0 ] || [ "${paths[-1]}" != rc=0 ]; then
    echo "verification-metadata-cold: cannot list Gradle lockfiles: refused, nothing was touched" >&2
    return 2
  fi
  paths[-1]="$VMC_META"
  vmc::_inside "${paths[@]}" && vmc::_file_or_absent "${paths[@]}" && vmc::_one_name "${paths[@]}"
}

# The statuses that mean an outcome of this script (see Exit above). A step that returns one of them
# after admission is reported with its own number, and the script exits 1 instead.
VMC_RESERVED=" 2 3 75 129 130 131 141 143 "

# Records a failed step of an admitted run. The first failure decides the exit; a later one is reported only.
vmc::_failed() { # <step> <status>
  if [ "$VMC_STATUS" -ne 0 ]; then
    echo "verification-metadata-cold: $1 also failed (exit $2); the exit stays that of the first failure ($VMC_FIRST)" >&2
  elif case "$VMC_RESERVED" in *" $2 "*) true ;; *) false ;; esac; then
    VMC_STATUS=1; VMC_FIRST="$1"
    echo "verification-metadata-cold: $1 failed with exit $2, a status this script reserves for its own outcomes: exit 1" >&2
  else
    VMC_STATUS="$2"; VMC_FIRST="$1"
    echo "verification-metadata-cold: $1 failed with exit $2" >&2
  fi
}

vmc::_step() { # <step> <command…>: runs the command; a failure is recorded by vmc::_failed and returned
  local rc=0
  "${@:2}" || rc=$?
  [ "$rc" -eq 0 ] || vmc::_failed "$1" "$rc"
  return "$rc"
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
  vmc::_step "writer pass 1 of 4 (all projects, --write-locks)" vmc::_gradle "${w[@]}" --write-locks \
    resolveAndLockAll :buildSrc:resolveAndLockAll help :modules:app:bootJar resolveDependencyVerificationSurface &&
  vmc::_step "writer pass 2 of 4 (-Pmysql)" vmc::_gradle "${w[@]}" -Pmysql \
    :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_step "writer pass 3 of 4 (-Poracle)" vmc::_gradle "${w[@]}" -Poracle \
    :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
  vmc::_step "writer pass 4 of 4 (-Pmysql -Poracle)" vmc::_gradle "${w[@]}" -Pmysql -Poracle \
    :modules:app:generateThirdPartyNotices --rerun
}

vmc::_fresh_home() { # <name> [<more directories to clear>…]: stop and remove any leftover home, then an empty one
  VMC_HOME="$VMC_ROOT/$VMC_COLD/$1"
  vmc::_clean "$VMC_COLD" "${@:2}" || return $?
  mkdir -p "$VMC_HOME"
}

# Each mode: its refusals return 2 before anything is written (the lock's 75 and 2 came first, in
# main). After them the run is admitted, and every status goes through vmc::_step / vmc::_failed.
vmc::write() {
  vmc::_inside "$VMC_COLD" && vmc::_writer_outputs || return $?
  vmc::_step "the leftover cold home's stop and removal, or the new home" vmc::_fresh_home writer || return "$VMC_STATUS"
  vmc::_writer
  vmc::_step "the final stop and removal of the cold home" vmc::_clean "$VMC_COLD"
  return "$VMC_STATUS"
}

# The emptied copy is the committed head through `   <components>`, then the two closing lines.
vmc::_emptied_ok() { # <file>
  grep -q '^   <components>$' "$1" && ! grep -q '<component ' "$1" &&
    [ "$(tail -n 2 "$1" | head -n 1)" = '   </components>' ] &&
    [ "$(tail -n 1 "$1")" = '</verification-metadata>' ]
}

# Puts the committed bytes back; called on every path once the working file was replaced, and by the EXIT trap.
# A failed attempt prints RESTORE FAILED with the command to type and returns the failing command's own status.
vmc::_restore() {
  local rc=0
  [ "$VMC_RESTORE" -eq 1 ] || return 0
  cp -- "$VMC_PRUNE/committed.xml" "$VMC_META" && git diff --quiet HEAD -- "$VMC_META" || rc=$?
  [ "$rc" -ne 0 ] || { VMC_RESTORE=0; return 0; }
  echo "verification-metadata-cold: RESTORE FAILED. Run: git restore --source=HEAD --worktree -- $VMC_META" >&2
  return "$rc"
}

# The EXIT trap of an inventory run, armed before its first write to the staging directory: any
# exit but 0 leaves no inventory (pending or published, this run's or an earlier one's), and the
# restore is attempted if it still needs to be verified. The exit status stays the same. This
# shell and the cp it starts ignore a second signal (Ctrl-C pressed twice) during this attempt.
vmc::_on_exit() {
  local rc=$?
  trap '' HUP INT QUIT PIPE TERM
  [ "$rc" -eq 0 ] || rm -f -- "$VMC_PRUNE/inventory.xml" "$VMC_PRUNE/inventory.xml.part"
  vmc::_restore
}

# The backup goes to exactly the file named (-T: never into a directory of that name) and is
# compared byte for byte before the emptied copy is built from it.
vmc::_backup() { # <backup file>
  local rc=0
  cp -T -- "$VMC_META" "$1" && cmp -s -- "$VMC_META" "$1" || rc=$?
  [ "$rc" -eq 0 ] || {
    echo "verification-metadata-cold: no backup of $VMC_META in $1; nothing was changed" >&2; return "$rc"; }
}

vmc::_emptied() { # <backup file> <emptied file>
  { sed -n '1,/^   <components>$/p' "$1" && tail -n 2 "$1"; } > "$2" || return $?
  vmc::_emptied_ok "$2" || {
    echo "verification-metadata-cold: the emptied copy is not the head plus two closing lines; nothing was changed" >&2
    return 1; }
}

vmc::inventory() {
  local committed="$VMC_PRUNE/committed.xml" emptied="$VMC_PRUNE/emptied.xml" inventory="$VMC_PRUNE/inventory.xml"
  local pending="$VMC_PRUNE/inventory.xml.part" others
  others="$(git status --porcelain --untracked-files=all)" || return 2
  [ -z "$others" ] || {
    echo "verification-metadata-cold: inventory needs a clean tree (metadata and lockfiles committed):" >&2
    printf '%s\n' "$others" >&2; return 2
  }
  vmc::_writer_outputs || return $?
  vmc::_inside "$VMC_COLD" "$VMC_PRUNE" "$committed" "$emptied" "$inventory" "$pending" || return $?
  vmc::_file_or_absent "$committed" "$emptied" "$inventory" "$pending" || return $?
  vmc::_one_name "$committed" || return $?   # overwritten in place below
  # Up to here a refusal touched nothing, an earlier run's inventory included. From here the run is
  # this one's: the earlier inventory goes first, and only exit 0 leaves one.
  trap 'vmc::_on_exit' EXIT
  trap 'exit 129' HUP; trap 'exit 130' INT; trap 'exit 131' QUIT; trap 'exit 141' PIPE; trap 'exit 143' TERM
  # Staging first; the working file is replaced only by a complete, checked emptied copy.
  vmc::_step "the staging directory $VMC_PRUNE" mkdir -p "$VMC_PRUNE" &&
  vmc::_step "the removal of the earlier staging files" rm -f -- "$inventory" "$pending" "$emptied" &&
  vmc::_step "the backup of $VMC_META" vmc::_backup "$committed" &&
  vmc::_step "the emptied copy" vmc::_emptied "$committed" "$emptied" &&
  vmc::_step "the leftover cold home's stop and removal, or the new home" vmc::_fresh_home writer ||
    return "$VMC_STATUS"
  VMC_RESTORE=1
  if vmc::_step "the emptied copy put in place of $VMC_META" cp -- "$emptied" "$VMC_META" && vmc::_writer; then
    others="$(git status --porcelain --untracked-files=all -- . ":(exclude)$VMC_META")" ||
      vmc::_failed "the tree's status after the writer" $?
    if [ "$VMC_STATUS" -ne 0 ]; then
      :
    elif [ -n "$others" ]; then
      echo "verification-metadata-cold: the writer changed more than $VMC_META: the committed locks are not" >&2
      echo "what this tree resolves. No inventory. Read the diff, then restore these paths with git restore:" >&2
      printf '%s\n' "$others" >&2; VMC_STATUS=3; VMC_FIRST="the lockfile check"
    else
      vmc::_step "the writer's output saved as $pending" cp -- "$VMC_META" "$pending"
    fi
  fi
  vmc::_step "the restore of the committed $VMC_META" vmc::_restore
  vmc::_step "the final stop and removal of the cold home" vmc::_clean "$VMC_COLD"
  # Published last: the committed file is back and the home is gone. The EXIT trap discards the rest.
  [ "$VMC_STATUS" -ne 0 ] || vmc::_step "the publication of $inventory" mv -- "$pending" "$inventory"
  return "$VMC_STATUS"
}

vmc::_row() { # <n> <witness regex or -> <gradle arguments…>
  local n="$1" witness="$2" log="$VMC_PRUNE/replay-logs/row-$1.log" e=0; shift 2
  vmc::_gradle "$@" > "$log" 2>&1 || e=$?
  if [ "$e" -eq 0 ] && [ "$witness" != - ] && ! grep -q -E -- "$witness" "$log"; then
    echo "replay row $n: exit 0 but no line matches '$witness': the step did not run" >&2; e=1
  fi
  echo "replay row $n exit=$e log=$log"
  [ "$e" -eq 0 ] || vmc::_failed "replay row $n" "$e"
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

vmc::_new_logs() { rm -rf -- "${VMC_ROOT:?}/$VMC_PRUNE/replay-logs" && mkdir -p "$VMC_PRUNE/replay-logs"; }

# buildSrc has no task that resolves all of its configurations without --write-locks.
# Removed first, so the file is always a new one: an old one is never written through.
vmc::_init_script() { # <file>
  rm -f -- "$1" && cat > "$1" <<'KTS'
allprojects {
    tasks.register("resolveEveryConfiguration") {
        notCompatibleWithConfigurationCache("resolves at execution time")
        doLast { configurations.filter { it.isCanBeResolved }.forEach { it.resolve() } }
    }
}
KTS
}

vmc::replay() {
  local before= init="$VMC_PRUNE/resolve-all.init.gradle.kts" notices='^Third-party notices: '
  vmc::_inside "$VMC_COLD" "${VMC_PROBE_CACHES[@]}" "$VMC_PRUNE" "$VMC_PRUNE/replay-logs" "$init" || return $?
  vmc::_file_or_absent "$init" || return $?
  vmc::_step "the leftover cold home's and caches' stop and removal, or the new home" \
    vmc::_fresh_home replay "${VMC_PROBE_CACHES[@]}" || return "$VMC_STATUS"
  vmc::_step "the new replay-logs directory" vmc::_new_logs &&
  vmc::_step "the init script $init" vmc::_init_script "$init" &&
  { before="$(sha256sum < "$VMC_META")" || vmc::_failed "the checksum of $VMC_META" $?; }
  # Row 1 is CI's cold-verify surface with the notices walk forced; rows 2-4 the writer's driver
  # builds; rows 5-7 buildSrc's whole graph, its lint tools and its TestKit probes.
  [ "$VMC_STATUS" -ne 0 ] ||
  { vmc::_row 1 "$notices" help :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun \
      resolveDependencyVerificationSurface &&
    vmc::_row 2 "$notices" -Pmysql :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
    vmc::_row 3 "$notices" -Poracle :modules:app:bootJar :modules:app:generateThirdPartyNotices --rerun &&
    vmc::_row 4 "$notices" -Pmysql -Poracle :modules:app:generateThirdPartyNotices --rerun &&
    vmc::_row 5 '^> Task :buildSrc:resolveEveryConfiguration$' -I "$init" :buildSrc:resolveEveryConfiguration &&
    vmc::_row 6 - :buildSrc:ktlintCheck :buildSrc:detekt --rerun-tasks &&
    vmc::_row 7 - :buildSrc:cleanTest :buildSrc:test &&
    vmc::_step "the TestKit recount" vmc::_recount; }
  [ -z "$before" ] || [ "$(sha256sum < "$VMC_META")" = "$before" ] || {
    echo "verification-metadata-cold: the replay changed $VMC_META; a strict replay writes nothing" >&2
    vmc::_failed "the replay's check that $VMC_META is unchanged" 1; }
  vmc::_step "the final stop and removal of the cold home and caches" vmc::_clean "$VMC_COLD" "${VMC_PROBE_CACHES[@]}"
  return "$VMC_STATUS"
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
