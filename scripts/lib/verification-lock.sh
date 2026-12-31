# shellcheck shell=bash
# One writer per canonical checkout across gate, pregate, lint and metadata.
# Keep fd 9 in the wrapper. Never unlink a live lock or pass it to a daemon.

# Default floor: estimate from recorded JVM peaks, rounded up to the GB (1 GB =
# 1024 MB), #1095. Peak resident memory: Gradle daemon 2047888 kB -> 2000 MB
# (lane 1058, 2026-11-22); Kotlin daemon 3.65 GB -> 3738 MB (full compile, run
# 20261009T134317Z-b3fef5b0-1423801); test JVM 4575140 kB -> 4468 MB at -Xmx2g
# (lane 1058, 2026-11-22, web suite). Sum 10206 MB -> 10240 MB (10 GB).
# No 1.5 x margin: follows the gate floor's rule (owner 2026-11-13,
# gate-stages.sh); applying that margin would round up to 15 GB.
# Not measured: all three JVMs in one cold run, the integration task with its
# own 6g heap, or guard-stage containers; these terms do not bound total RSS.
# Changing the pregate's -Pdp.test.heap means measuring the test JVM again and
# updating its term; the self-test ties the measured heap to the pregate's heap.
VERIFICATION_PREGATE_TEST_HEAP=2g
VERIFICATION_PREGATE_PEAK_MB=(2000 3738 4468)
VERIFICATION_MEM_FLOOR_DEFAULT_MB=$(( (VERIFICATION_PREGATE_PEAK_MB[0] + VERIFICATION_PREGATE_PEAK_MB[1] + VERIFICATION_PREGATE_PEAK_MB[2] + 1023) / 1024 * 1024 ))

# Prints the floor in MB; garbage falls back to the default with a stderr line.
verification::_mem_floor_mb() {
  local raw="${DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB-}"
  if [ -z "$raw" ]; then
    printf '%s\n' "$VERIFICATION_MEM_FLOOR_DEFAULT_MB"
  elif [[ "$raw" =~ ^[0-9]{1,9}$ ]]; then
    printf '%s\n' "$((10#$raw))"
  else
    echo "verification: DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB='$raw' is not an integer of at most 9 digits; using the default ${VERIFICATION_MEM_FLOOR_DEFAULT_MB} MB" >&2
    printf '%s\n' "$VERIFICATION_MEM_FLOOR_DEFAULT_MB"
  fi
}

# Prints MemAvailable in MiB (or empty if /proc/meminfo is unreadable).
verification::_mem_avail_mb() {
  awk '/^MemAvailable:/ { print int($2 / 1024); exit }' /proc/meminfo 2>/dev/null
}

# Returns 0 when admitted, 75 below the floor, 2 when MemAvailable is unreadable.
verification::_check_memory() {
  local floor avail
  floor="$(verification::_mem_floor_mb)"
  [ "$floor" -gt 0 ] || return 0
  avail="$(verification::_mem_avail_mb)"
  if [ -z "$avail" ]; then
    echo "verification refused: cannot read MemAvailable from /proc/meminfo (set DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB=0 to skip the floor)" >&2
    return 2
  fi
  if [ "$avail" -lt "$floor" ]; then
    echo "verification refused: MemAvailable $avail MB below floor $floor MB (DATAPIPELINES_VERIFICATION_MEM_FLOOR_MB)" >&2
    return 75
  fi
}

# Keep the historical lint filename so the installed runner and older
# checkout-local checks agree on the same key.
verification::_lint_lock() {
  local key
  key=$(printf '%s' "$2" | sha256sum) || return 2
  printf '%s/verification.lint.%s.lock' "$1" "${key:0:16}"
}

verification::lock() {
  local dir="${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines" root lock rc
  root=$(realpath -e -- "$2") || return 2
  verification::_check_memory || return $?
  mkdir -p -m700 "$dir" || return 2
  lock=$(verification::_lint_lock "$dir" "$root") || return 2
  exec 9>>"$lock" || return 2
  flock -n -E 75 9 || {
    rc=$?
    exec 9>&-
    if (( rc != 75 )); then return 2; fi
    echo "verification busy: checkout already in use: $root" >&2
    return 75
  }
  if declare -F workstation_hold_verification >/dev/null; then
    workstation_hold_verification || return 125
  fi
}

# The relay alone needs private localhost ports. For standalone wrappers,
# fingerprint the actual binaries in the generated Node launcher as well.
verification::isolate_relay() {
  [[ -f modules/web/src/test/js/dashboard-relay-check.test.mjs ]] || return 0
  declare -F workstation_stage >/dev/null && return 0
  local node bubble sum
  node=$(type -P node) && bubble=$(type -P bwrap) && [[ $node == /* && $bubble == /* ]] || {
    echo 'Web relay checks require node and bwrap with network namespaces' >&2
    return 2
  }
  sum=$(sha256sum "$node" "$bubble") || return 2
  VERIFICATION_RELAY_BIN=$(mktemp -d) || return 2
  trap 'rm -f -- "$VERIFICATION_RELAY_BIN/node"; rmdir -- "$VERIFICATION_RELAY_BIN"' EXIT
  {
    printf '#!/bin/bash\nset -eu\nnode=%q\nbubble=%q\nfingerprint=%q\n' "$node" "$bubble" "$sum"
    cat <<'NODE'
for arg in "$@"; do
  case "$arg" in
    */dashboard-relay-check.test.mjs|dashboard-relay-check.test.mjs)
      exec "$bubble" --die-with-parent --unshare-net --bind / / --dev-bind /dev /dev -- "$node" "$@" ;;
  esac
done
exec "$node" "$@"
NODE
  } > "$VERIFICATION_RELAY_BIN/node" || return 2
  chmod 700 "$VERIFICATION_RELAY_BIN/node" || return 2
  export PATH="$VERIFICATION_RELAY_BIN:$PATH"
}

# The workstation service declares a delegated stage cgroup. Its non-exported
# shell function moves each command there and returns only after the cgroup is
# empty. Portable standalone runs keep the foreground command and its status.
verification::run_stage() {
  if declare -F workstation_stage >/dev/null; then
    workstation_stage_confirmed=0
    workstation_stage "$@" 9>&- 10>&- 11>&-
  else
    "$@" 9>&- 10>&- 11>&-
  fi
}

# Print on the caller's stderr once its redirection has ended and (for a
# pregate run) the stage log has been archived. A portable command can return
# 125 as an ordinary failure, eligible for the requested diagnostic run.
verification::require_stage_owner() {
  if declare -F workstation_stage >/dev/null && [[ ${workstation_stage_confirmed:-0} != 1 ]]; then
    echo "verification: stage ownership failed (exit $1), aborting verification. Log: $2" >&2
    exit 125
  fi
}

# Gradle accepts clustered single-letter switches and separate property values.
# Stop scanning a cluster at an option whose remainder is its value.
verification::check_gradle_args() {
  local arg cluster property value
  while (( $# )); do
    arg=$1; shift
    cluster= property=
    case "$arg" in
      --) return 0 ;;
      --continuous|--daemon|--foreground) ;;
      --project-prop|--system-prop) property=${1-}; (( $# == 0 )) || shift ;;
      --project-prop=*|--system-prop=*) property=${arg#*=} ;;
      --*) continue ;;
      -?*)
        cluster=${arg#-}
        while [[ -n $cluster ]]; do
          case "$cluster" in
            t*) break ;;
            [DP]*)
              property=${cluster:1}
              if [[ -z $property && $# -gt 0 ]]; then property=$1; shift; fi
              break ;;
            [pgcIxbFM]*) break ;;
          esac
          cluster=${cluster:1}
        done
        [[ $cluster == t* || -n $property ]] || continue ;;
      *) continue ;;
    esac
    if [[ $property == *=* ]]; then
      value=${property#*=}
      property=${property%%=*}=${value,,}
    fi
    case "$property" in
      '') [[ $arg == --daemon || $arg == --continuous || $arg == --foreground || $cluster == t* ]] || continue ;;
      org.gradle.daemon=true|kotlin.compiler.execution.strategy=daemon) ;;
      *) continue ;;
    esac
    echo "verification: persistent Gradle mode is unsupported: $arg ${property:-}" >&2
    return 2
  done
}
