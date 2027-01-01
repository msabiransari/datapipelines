#!/usr/bin/env bash
# app-sh-start-test.sh — what `./app.sh --start` does while the app is still booting,
# when the app is dead, under --demo, under host custody, under operator-dist reuse/reclaim,
# under APP_PAGES_REHEARSAL=1, and under bounded Docker admission timeouts (#1353).
#
# THE STUB REFUSES (P34). scripts/lib/docker-stub.sh records every invocation and exits 97
# on anything the test did not explicitly fake — no fallthrough to the real binary.
#
#   bash scripts/app-sh-start-test.sh

set -euo pipefail
cd "$(dirname "$0")/.."
# shellcheck source=scripts/lib/docker-stub.sh
source "scripts/lib/docker-stub.sh"

ORIG_HOME="${HOME}"
ORIG_XDG_STATE="${XDG_STATE_HOME:-}"

tmp=$(mktemp -d)
linked=""
ext=""
CHILD_PIDS=()

PROJECT_MAIN="appstarttest$$"
PROJECT_A="appstarta$$"
PROJECT_B="appstartb$$"
TEST_PROJECTS=("$PROJECT_MAIN" "$PROJECT_A" "$PROJECT_B")

snapshot_real_state() {
  local p root
  for p in "${TEST_PROJECTS[@]}"; do
    for root in "$ORIG_HOME/.local/state" ${ORIG_XDG_STATE:+"$ORIG_XDG_STATE"}; do
      if [[ -e "$root/datapipelines/pages/compose/$p" ]]; then
        printf '%s\n' "$root/datapipelines/pages/compose/$p"
      fi
    done
  done | sort -u
}

PRE_REAL_STATE="$(snapshot_real_state)"

cleanup() {
  local rc=$?
  local pid
  for pid in "${CHILD_PIDS[@]:-}"; do
    [[ -n $pid ]] && kill "$pid" 2>/dev/null || true
    [[ -n $pid ]] && wait "$pid" 2>/dev/null || true
  done
  local post_real_state
  post_real_state="$(snapshot_real_state)"
  rm -rf "$tmp" ${linked:+"$linked"} ${ext:+"$ext"}
  if [[ $post_real_state != "$PRE_REAL_STATE" ]]; then
    echo "app-sh-start-test: FAIL — real state root modified during test (before='$PRE_REAL_STATE' after='$post_real_state')" >&2
    exit 1
  fi
  exit "$rc"
}
trap cleanup EXIT

# Sandbox layout: copy real app.sh, defaults.env, secrets.env.example, custody.sh, and rehearsal overlay.
mkdir -p "$tmp/bin" "$tmp/deploy/env" "$tmp/deploy/pages" "$tmp/home"
chmod 0700 "$tmp/home"
cp app.sh "$tmp/app.sh"
cp deploy/env/defaults.env "$tmp/deploy/env/defaults.env"
cp deploy/secrets.env.example "$tmp/deploy/secrets.env.example"
cp deploy/pages/custody.sh "$tmp/deploy/pages/custody.sh"
cp deploy/compose.pages-rehearsal.yml "$tmp/deploy/compose.pages-rehearsal.yml"
cat >"$tmp/deploy/secrets.env" <<'EOF'
SPRING_DATASOURCE_PASSWORD=stub
SPRING_FLYWAY_PASSWORD=stub
POSTGRES_PASSWORD=stub
DATAPIPELINES_REDIS_PASSWORD=stub
DATAPIPELINES_JWT_SECRET=stub
DATAPIPELINES_DB_ENCRYPTION_KEY=stub
DATAPIPELINES_AUTH_LOCAL_BOOTSTRAP_PASSWORD=stubpw
DATAPIPELINES_AUTH_BOOTSTRAP_ADMIN_EMAIL=admin@local.test
EOF

ARGV_LOG="$tmp/docker-argv.log"
IMG_A="aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
IMG_B="bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb"
IMG_C="cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc"
STUB_IMAGE_ID="$IMG_A"
STUB_IMAGE_LS="$IMG_A"
STUB_IMAGE_LS_RC="0"
STUB_INSPECT_STALL="0"
STUB_CP_STALL="0"
STUB_BARRIER_FILE=""
STUB_BARRIER_RELEASE=""

make_stub_docker() {
  local state="$1" row="${2:-}" loader_exit="${3:-0}"
  write_docker_stub "$tmp/bin/docker" "$ARGV_LOG" <<FAKE
if [[ \${1:-} == image && \${2:-} == ls ]]; then
  if [[ "$STUB_IMAGE_LS_RC" != "0" ]]; then
    for id in $STUB_IMAGE_LS; do echo "sha256:\$id"; done
    exit $STUB_IMAGE_LS_RC
  fi
  for id in $STUB_IMAGE_LS; do echo "sha256:\$id"; done
  exit 0
fi
if [[ \${1:-} == image && \${2:-} == inspect ]]; then
  if [[ "$STUB_INSPECT_STALL" == "1" ]]; then sleep 30; fi
  echo "sha256:$STUB_IMAGE_ID"
  exit 0
fi
if [[ \${1:-} == create && \$* == *"--network none"* ]]; then
  echo "stub-scratch-cid"
  exit 0
fi
if [[ \${1:-} == cp && \$* == *"stub-scratch-cid:/app/datapipelines.jar"* ]]; then
  if [[ "$STUB_CP_STALL" == "1" ]]; then sleep 90; fi
  printf 'PK-stub-jar' >"\${@: -1}"
  exit 0
fi
if [[ \${1:-} == rm && \${2:-} == -f && \${3:-} == stub-scratch-cid ]]; then
  exit 0
fi
if [[ \${1:-} == run && \$* == *"PrepareMixedMain"* && \$* == *"--verify-fleet"* ]]; then
  if [[ -n "$STUB_BARRIER_FILE" ]]; then
    touch "$STUB_BARRIER_FILE"
    _w=0
    while [[ ! -f "$STUB_BARRIER_RELEASE" && \$_w -lt 100 ]]; do
      sleep 0.1
      _w=\$((_w + 1))
    done
    [[ -f "$STUB_BARRIER_RELEASE" ]] || exit 1
  fi
  echo '{"status":"verified"}'
  exit 0
fi
if [[ \$* == *"ps -q datapipelines"* ]]; then
  echo "stub-app-cid"
  exit 0
fi
if [[ \${1:-} == inspect && \${2:-} == stub-app-cid ]]; then
  echo "sha256:$STUB_IMAGE_ID"
  exit 0
fi
if [[ \$* == *"up -d --wait"* ]]; then exit 1; fi
if [[ \$* == *"ps -a --format json"* ]]; then
  echo "{\"Service\":\"\${@: -1}\",\"State\":\"exited\",\"ExitCode\":$loader_exit}"
  exit 0
fi
if [[ \$* == *"ps --format json"* ]]; then
  echo '[{"Service":"datapipelines","State":"$state"}]'
  exit 0
fi
if [[ \$* == *"exec -T postgres"* ]]; then printf '%s' '$row'; exit 0; fi
if [[ \$* == *"logs"* ]]; then echo '(stub: no logs)'; exit 0; fi
if [[ \${1:-} == run && \$* == *"./gradlew"* ]]; then
  { echo "== modules/*/build when the build ran =="; ls -AR "$tmp"/modules/*/build 2>/dev/null; } >"$tmp/run-saw.log"
  mkdir -p "$tmp/modules/app/build" "$tmp/modules/pages/build/install/prepare-mixed/lib" "$tmp/modules/pages/build/install/prepare-mixed/bin"
  : >"$tmp/modules/app/build/from-docker.class"
  printf 'prepare-mixed-lib-v1' >"$tmp/modules/pages/build/install/prepare-mixed/lib/pages-prepare.jar"
  printf '#!/usr/bin/env bash\nexit 0\n' >"$tmp/modules/pages/build/install/prepare-mixed/bin/prepare-mixed"
  chmod +x "$tmp/modules/pages/build/install/prepare-mixed/bin/prepare-mixed"
  exit 0
fi
if [[ \${1:-} == build && \$* == *"-t "* ]]; then exit 0; fi
FAKE
}

make_stub_curl() {
  cat >"$tmp/bin/curl" <<CURL
#!/usr/bin/env bash
[[ "$1" == up ]] && exit 0
exit 22
CURL
  chmod +x "$tmp/bin/curl"
}

seed_dist() { # <home> <project> <image_id>
  local h="$1" proj="$2" id="$3"
  local proj_dir="$h/.local/state/datapipelines/pages/compose/$proj"
  local dir="$proj_dir/operator-dist/$id"
  (umask 077 && mkdir -p "$dir/lib" "$dir/bin")
  chmod 0700 "$proj_dir" "$proj_dir/operator-dist"
  printf 'prepare-mixed-lib-v1' >"$dir/lib/pages-prepare.jar"
  printf '#!/usr/bin/env bash\nexit 0\n' >"$dir/bin/prepare-mixed"
  chmod +x "$dir/bin/prepare-mixed"
  python3 - "$dir" "$id" <<'PY'
import hashlib, json, os, sys
from pathlib import Path
root = Path(sys.argv[1])
files = {}
for cur, dirs, names in os.walk(root):
    for n in sorted(names):
        p = Path(cur) / n
        rel = p.relative_to(root).as_posix()
        if rel != "manifest.json":
            files[rel] = hashlib.sha256(p.read_bytes()).hexdigest()
(root / "manifest.json").write_text(json.dumps({"version": 1, "image_id": sys.argv[2], "files": files}, sort_keys=True))
PY
}

run_in_sandbox() {
  local h="${SANDBOX_HOME:-$tmp/home}"
  (cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED -u APP_PAGES_REHEARSAL \
    HOME="$h" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
    "$@" 2>&1)
}

run_start() {
  run_in_sandbox env HEALTH_WAIT_SECONDS="${1:-10}" bash app.sh --start --no-build
}

run_start_build() {
  run_in_sandbox env HEALTH_WAIT_SECONDS="${1:-10}" bash app.sh --start
}

run_start_demo() {
  run_in_sandbox env HEALTH_WAIT_SECONDS=10 bash app.sh --start --no-build --demo "$1"
}

fail() { echo "app-sh-start-test: $*" >&2; exit 1; }

# Seed verified operator-dist for IMG_A so --no-build cases 1..7 exercise healthy reuse.
seed_dist "$tmp/home" "$PROJECT_MAIN" "$IMG_A"

# 1. Container still running, health never answers -> the bound, guidance, exit 0.
make_stub_docker "running"
make_stub_curl down
: >"$ARGV_LOG"
out=$(run_start 10) || fail "a still-booting container must exit 0, got:
$out"
grep -q "STILL starting" <<<"$out" || fail "expected the bounded-wait message, got:
$out"
grep -q "still booting (0s" <<<"$out" || fail "expected a progress line while waiting, got:
$out"
grep -q "app.sh --status" <<<"$out" || fail "the message must point at ./app.sh --status, got:
$out"
grep -q "deploy/compose.yml" "$ARGV_LOG" || fail "ordinary stock start must select deploy/compose.yml"
if grep -q "deploy/compose.pages-rehearsal.yml" "$ARGV_LOG"; then
  fail "ordinary stock start without APP_PAGES_REHEARSAL must not include rehearsal overlay"
fi

# 2. Container gone (crashed/exited) -> the hard failure, exit 1.
make_stub_docker "exited"
if out=$(run_start 300); then
  fail "an exited container must exit 1, but --start succeeded:
$out"
fi
grep -q "app container is not running" <<<"$out" || fail "expected the hard-failure message, got:
$out"

# 3. Health answers -> UP, and the login that the DATABASE reports (T137).
make_stub_docker "running" "admin@local.test|t"
make_stub_curl up
out=$(run_start 10) || fail "a healthy stack must exit 0, got:
$out"
grep -q "UP — http://localhost:18976" <<<"$out" || fail "expected the UP line, got:
$out"
grep -q "LOGIN: admin@local.test / stubpw" <<<"$out" \
  || fail "a healthy --start must print the seeded login and its one-time password, got:
$out"

# 5. First start scaffolds missing deploy/secrets.env.
rm -f "$tmp/deploy/secrets.env"
make_stub_docker "running" ""
make_stub_curl up
out=$(run_start 10) || fail "--start on a machine with no secrets.env must still work, got:
$out"
[ -f "$tmp/deploy/secrets.env" ] || fail "--start did not scaffold the missing deploy/secrets.env"
grep -q "FIRST START" <<<"$out" || fail "--start must say the seed fires at THIS boot, got:
$out"
grep -q "app.sh --scaffold" <<<"$out" || fail "the first-start notice must point at --scaffold, got:
$out"

# 6. --demo nyc,trade with every loader exited 0.
make_stub_docker "running" "admin@local.test|t" 0
make_stub_curl up
out=$(run_start_demo nyc,trade) || fail "a demo start whose loaders all exited 0 must exit 0, got:
$out"
grep -q "demo data loaded (nyc,trade)" <<<"$out" || fail "expected the demo line, got:
$out"
grep -q "http://localhost:18976/api-keys" <<<"$out" || fail "the demo message must send the person to /api-keys, got:
$out"
for svc in sample-data-roles sample-data sample-data-mysql sample-data-trade sample-data-trade-mysql; do
  grep -q "ps -a --format json $svc\$" "$ARGV_LOG" || fail "missing loader check for $svc"
done

# 7. --demo nyc with a loader exited 1.
make_stub_docker "running" "admin@local.test|t" 1
make_stub_curl up
if out=$(run_start_demo nyc); then
  fail "a demo start with a failed loader must exit 1"
fi
grep -q "demo data NOT loaded" <<<"$out" || fail "expected the loader failure message"
grep -q "sample-data-mysql (exited, exit 1)" <<<"$out" || fail "expected failing loader name"

# 7b. Missing database logins refused BEFORE building or starting.
cp "$tmp/deploy/secrets.env" "$tmp/secrets.kept"
grep -vE '^(SPRING_FLYWAY_PASSWORD|POSTGRES_PASSWORD)=' "$tmp/secrets.kept" >"$tmp/deploy/secrets.env"
make_stub_docker "running" "admin@local.test|t"
make_stub_curl up
: >"$ARGV_LOG"
if out=$(run_start 10); then
  fail "--start with missing DB logins must refuse"
fi
grep -q "has no value for: SPRING_FLYWAY_PASSWORD POSTGRES_PASSWORD\." <<<"$out" || fail "must name both missing vars"
if grep -qE ' (up|run|build) ' "$ARGV_LOG"; then
  fail "refusal came after starting something: $(cat "$ARGV_LOG")"
fi
mv "$tmp/secrets.kept" "$tmp/deploy/secrets.env"

# 8. #281 build stamp & wipe semantics (with installPrepareMixedDist alongside bootJar).
stamp="$tmp/.gradle-docker/app-sh-build.stamp"
make_stub_docker "running" "admin@local.test|t"
make_stub_curl up
start_build_saw() {
  rm -f "$tmp/run-saw.log"
  out=$(run_start_build 10) || fail "build --start must exit 0, got:
$out"
  [ -s "$tmp/run-saw.log" ] || fail "build did not run ./gradlew"
}
mkdir -p "$tmp/modules/app/build"
: >"$tmp/modules/app/build/stale.class"
start_build_saw
grep -q "stale.class" "$tmp/run-saw.log" && fail "8a: stale.class was not wiped"
grep -q ":modules:pages:installPrepareMixedDist" "$ARGV_LOG" || fail "8a: build must invoke :modules:pages:installPrepareMixedDist"
start_build_saw
grep -q "wiping" <<<"$out" && fail "8b: unexpected wipe on incremental build"
grep -q "from-docker.class" "$tmp/run-saw.log" || fail "8b: incremental build lost from-docker.class"
touch -d '+2 seconds' "$tmp/modules/app/build/host.class"
start_build_saw
grep -q "wiping build outputs not written by app.sh" <<<"$out" || fail "8c: host file did not trigger wipe"
linked="$(mktemp -d)"
: >"$linked/keep.txt"
rm -f "$stamp"
mkdir -p "$tmp/modules/web"
rm -rf "$tmp/modules/web/build"
ln -s "$linked" "$tmp/modules/web/build"
start_build_saw
[ -f "$linked/keep.txt" ] || fail "8d: followed symlink"
rm -rf "$linked"; linked=""
ext="$(mktemp -d)"
mkdir -p "$ext/build"
: >"$ext/build/keep.txt"
ln -s "$ext" "$tmp/modules/extmod"
rm -f "$stamp"
start_build_saw
[ -f "$ext/build/keep.txt" ] || fail "8e: deleted outside checkout"
rm -f "$tmp/modules/extmod"; rm -rf "$ext"; ext=""

# 9. #1353 operator-dist retention, --no-build reuse/refusal, reclaim, partial inventory preservation, and rehearsal selector.
other_sentinel="$tmp/home/.local/state/datapipelines/pages/compose/otherproj/operator-dist/sentinel.txt"
mkdir -p "$(dirname "$other_sentinel")"
printf 'keep-me' >"$other_sentinel"

# 9a. --no-build reuses IMG_A with ZERO ./gradlew calls; present rollback IMG_B kept; absent IMG_C reclaimed.
seed_dist "$tmp/home" "$PROJECT_MAIN" "$IMG_B"
seed_dist "$tmp/home" "$PROJECT_MAIN" "$IMG_C"
STUB_IMAGE_ID="$IMG_A"
STUB_IMAGE_LS="$IMG_A $IMG_B"
STUB_IMAGE_LS_RC="0"
make_stub_docker "running" "admin@local.test|t"
: >"$ARGV_LOG"
out=$(run_start 10) || fail "9a: --no-build reuse failed:
$out"
grep -q "./gradlew" "$ARGV_LOG" && fail "9a: --no-build must make ZERO ./gradlew calls"
[ -d "$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist/$IMG_A" ] || fail "9a: IMG_A lost"
[ -d "$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist/$IMG_B" ] || fail "9a: rollback IMG_B lost"
[ ! -e "$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist/$IMG_C" ] || fail "9a: absent IMG_C was not reclaimed"
[ -f "$other_sentinel" ] || fail "9a: touched another project's cache"

# 9b. Partial/failing inventory preserves B and C.
seed_dist "$tmp/home" "$PROJECT_MAIN" "$IMG_C"
STUB_IMAGE_LS="$IMG_A"
STUB_IMAGE_LS_RC="1"
make_stub_docker "running" "admin@local.test|t"
out=$(run_start 10) || fail "9b: failing inventory must not block healthy admission:
$out"
[ -d "$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist/$IMG_B" ] || fail "9b: failing inventory reclaimed B"
[ -d "$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist/$IMG_C" ] || fail "9b: failing inventory reclaimed C"
STUB_IMAGE_LS="$IMG_A $IMG_B"
STUB_IMAGE_LS_RC="0"

# 9c. Interrupted staging cleanup + missing/deleted-file/corrupted-bytes --no-build refusals & rebuild recovery.
dist_root="$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/operator-dist"
mkdir -p "$dist_root/.staging.interrupted"
printf 'partial' >"$dist_root/.staging.interrupted/manifest.json"
rm -rf "$dist_root/$IMG_A"
make_stub_docker "running" "admin@local.test|t"
: >"$ARGV_LOG"
if out=$(run_start 10); then fail "9c: missing dist must refuse --no-build"; fi
[ ! -e "$dist_root/.staging.interrupted" ] || fail "9c: abandoned staging was not removed"
grep -q "./app.sh --start" <<<"$out" || fail "9c: refusal must name rebuild command, got:
$out"
grep -q "up -d" "$ARGV_LOG" && fail "9c: refused --no-build staged containers"

# Rebuild restores verified dist; then delete one file -> refuses; then mutate one file -> refuses.
out=$(run_start_build 10) || fail "9c: rebuild failed:
$out"
rm -f "$dist_root/$IMG_A/bin/prepare-mixed"
: >"$ARGV_LOG"
if out=$(run_start 10); then fail "9c: missing file in dist must refuse --no-build"; fi
grep -q "./app.sh --start" <<<"$out" || fail "9c: missing-file refusal must name rebuild command"
grep -q "up -d" "$ARGV_LOG" && fail "9c: missing-file refusal staged containers"
out=$(run_start_build 10) || fail "9c: rebuild after missing file failed"

printf 'tampered' >>"$dist_root/$IMG_A/lib/pages-prepare.jar"
: >"$ARGV_LOG"
if out=$(run_start 10); then fail "9c: corrupted bytes in dist must refuse --no-build"; fi
grep -q "./app.sh --start" <<<"$out" || fail "9c: corrupt refusal must name rebuild command"
grep -q "up -d" "$ARGV_LOG" && fail "9c: corrupt refusal staged containers"
out=$(run_start_build 10) || fail "9c: rebuild after tamper failed"
out=$(run_start 10) || fail "9c: --no-build after rebuild must succeed"

# 9d. APP_PAGES_REHEARSAL=1 selects compose.pages-rehearsal.yml, rewrites bare port to 127.0.0.1, refuses 0.0.0.0.
make_stub_docker "running" "admin@local.test|t"
: >"$ARGV_LOG"
out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
  APP_PAGES_REHEARSAL=1 HEALTH_WAIT_SECONDS=10 bash app.sh --start --no-build 2>&1) \
  || fail "9d: rehearsal --no-build reuse failed:
$out"
grep -q "deploy/compose.pages-rehearsal.yml" "$ARGV_LOG" || fail "9d: rehearsal selector did not include compose.pages-rehearsal.yml"
grep -q "port=127.0.0.1:18976" <<<"$out" || fail "9d: rehearsal selector must bind bare port to loopback 127.0.0.1, got:
$out"
if out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT="0.0.0.0:18976" \
  APP_PAGES_REHEARSAL=1 bash app.sh --start --no-build 2>&1); then
  fail "9d: rehearsal selector must refuse non-loopback 0.0.0.0"
fi

# 10. #1353 host custody lock contention, XDG_STATE_HOME invariance, override path, invalid paths, and concurrent projects.
lock_default="$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/enrollment.lock"
mkdir -p "$(dirname "$lock_default")"
chmod 0700 "$(dirname "$lock_default")"
(
  exec 8>>"$lock_default"
  chmod 0600 "$lock_default"
  flock -x 8
  touch "$tmp/lock-held"
  sleep 30
) &
holder_pid=$!
CHILD_PIDS+=("$holder_pid")
for _ in $(seq 1 50); do [[ -f "$tmp/lock-held" ]] && break; sleep 0.05; done
: >"$ARGV_LOG"
if out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED -u XDG_STATE_HOME \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
  bash app.sh --start --no-build 2>&1); then
  fail "10a: contended default lock (XDG unset) must refuse immediately"
fi
[[ ! -s $ARGV_LOG ]] || fail "10a: contended start must not invoke docker"
if out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED \
  XDG_STATE_HOME="$tmp/alt-xdg" HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
  bash app.sh --start --no-build 2>&1); then
  fail "10b: contended default lock (XDG set) must STILL refuse on \$HOME/.local/state"
fi
kill "$holder_pid" 2>/dev/null || true; wait "$holder_pid" 2>/dev/null || true
out=$(run_start 10) || fail "10c: uncontended default lock must succeed"

# Override lock file contention & release.
mkdir -p "$tmp/override-lock-dir"
chmod 0700 "$tmp/override-lock-dir"
override_lock="$tmp/override-lock-dir/custom.lock"
(
  exec 8>>"$override_lock"
  chmod 0600 "$override_lock"
  flock -x 8
  touch "$tmp/override-held"
  sleep 30
) &
holder_pid=$!
CHILD_PIDS+=("$holder_pid")
for _ in $(seq 1 50); do [[ -f "$tmp/override-held" ]] && break; sleep 0.05; done
if out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_INHERITED DP_PAGES_CUSTODY_LOCK_FILE="$override_lock" \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
  bash app.sh --start --no-build 2>&1); then
  fail "10d: contended override lock must refuse"
fi
kill "$holder_pid" 2>/dev/null || true; wait "$holder_pid" 2>/dev/null || true
out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_INHERITED DP_PAGES_CUSTODY_LOCK_FILE="$override_lock" \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
  HEALTH_WAIT_SECONDS=10 bash app.sh --start --no-build 2>&1) || fail "10e: released override lock must succeed"

# Three invalid lock-file overrides in fresh homes: relative, group-writable parent, existing directory.
for case_idx in 1 2 3; do
  fh="$tmp/fresh-home-$case_idx"
  mkdir -p "$fh/.local/state/datapipelines/pages/compose/$PROJECT_MAIN"
  chmod 0700 "$fh" "$fh/.local/state/datapipelines/pages/compose/$PROJECT_MAIN"
  case "$case_idx" in
    1) bad_lock="relative.lock" ;;
    2) mkdir -p "$fh/gw"; chmod 0770 "$fh/gw"; bad_lock="$fh/gw/enrollment.lock" ;;
    3) mkdir -p "$fh/dirlock/asdir"; chmod 0700 "$fh/dirlock"; bad_lock="$fh/dirlock/asdir" ;;
  esac
  : >"$ARGV_LOG"
  if out=$(cd "$tmp" && env -u DP_PAGES_CUSTODY_INHERITED DP_PAGES_CUSTODY_LOCK_FILE="$bad_lock" \
    HOME="$fh" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_MAIN" APP_HOST_PORT=18976 \
    bash app.sh --start --no-build 2>&1); then
    fail "10f-$case_idx: invalid lock path ($bad_lock) must refuse"
  fi
  [[ ! -e "$fh/.local/state/datapipelines/pages/compose/$PROJECT_MAIN/enrollment.lock" ]] \
    || fail "10f-$case_idx: default lock file must stay absent on invalid override"
  [[ ! -s $ARGV_LOG ]] || fail "10f-$case_idx: invalid lock must make zero docker calls"
done

# Two concurrent virgin stock starts under distinct projects sharing $tmp/home with a barrier.
seed_dist "$tmp/home" "$PROJECT_A" "$IMG_A"
seed_dist "$tmp/home" "$PROJECT_B" "$IMG_A"
STUB_BARRIER_FILE="$tmp/barrier-entered-a"
STUB_BARRIER_RELEASE="$tmp/barrier-release-a"
make_stub_docker "running" "admin@local.test|t"
(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED -u APP_PAGES_REHEARSAL \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_A" APP_HOST_PORT=18981 \
  HEALTH_WAIT_SECONDS=10 bash app.sh --start --no-build >"$tmp/conc-a.out" 2>&1) &
pid_a=$!
CHILD_PIDS+=("$pid_a")
for _ in $(seq 1 100); do [[ -f "$STUB_BARRIER_FILE" ]] && break; sleep 0.05; done
[[ -f "$STUB_BARRIER_FILE" ]] || fail "10g: project A never entered admission barrier"
STUB_BARRIER_FILE=""
STUB_BARRIER_RELEASE=""
make_stub_docker "running" "admin@local.test|t"
(cd "$tmp" && env -u DP_PAGES_CUSTODY_LOCK_FILE -u DP_PAGES_CUSTODY_INHERITED -u APP_PAGES_REHEARSAL \
  HOME="$tmp/home" PATH="$tmp/bin:$PATH" APP_COMPOSE_PROJECT="$PROJECT_B" APP_HOST_PORT=18982 \
  HEALTH_WAIT_SECONDS=10 bash app.sh --start --no-build >"$tmp/conc-b.out" 2>&1) \
  || fail "10g: project B failed while project A held its own custody lock: $(cat "$tmp/conc-b.out")"
touch "$tmp/barrier-release-a"
wait "$pid_a" || fail "10g: project A failed after barrier release: $(cat "$tmp/conc-a.out")"
lock_a="$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_A/enrollment.lock"
lock_b="$tmp/home/.local/state/datapipelines/pages/compose/$PROJECT_B/enrollment.lock"
[[ -f $lock_a && -f $lock_b ]] || fail "10g: missing distinct lock files"
[[ $(stat -c '%d:%i' "$lock_a") != "$(stat -c '%d:%i' "$lock_b")" ]] || fail "10g: lock files must be distinct"

# 11. #1353 bounded 10s inspect timeout (and recovery) + 60s archive-copy timeout (and recovery).
STUB_INSPECT_STALL="1"
make_stub_docker "running" "admin@local.test|t"
: >"$ARGV_LOG"
if out=$(run_start 10); then fail "11a: stalled image inspect must time out and exit nonzero"; fi
grep -q "timed out reading image inspect" <<<"$out" || fail "11a: expected inspect timeout wording, got:
$out"
grep -q "up -d" "$ARGV_LOG" && fail "11a: stalled inspect must never stage candidate"
STUB_INSPECT_STALL="0"
make_stub_docker "running" "admin@local.test|t"
out=$(run_start 10) || fail "11a: recovery after inspect stall failed:
$out"

if [[ "${APP_SH_START_TEST_SKIP_60S:-0}" != "1" ]]; then
  STUB_CP_STALL="1"
  make_stub_docker "running" "admin@local.test|t"
  : >"$ARGV_LOG"
  if out=$(run_start 10); then fail "11b: stalled archive copy must time out and exit nonzero"; fi
  grep -q "timed out reading archive copy" <<<"$out" || fail "11b: expected archive-copy timeout wording, got:
$out"
  grep -q "rm -f stub-scratch-cid" "$ARGV_LOG" || fail "11b: scratch container must be cleaned up on timeout"
  grep -q "up -d" "$ARGV_LOG" && fail "11b: stalled archive copy must never stage candidate"
  STUB_CP_STALL="0"
  make_stub_docker "running" "admin@local.test|t"
  out=$(run_start 10) || fail "11b: recovery after archive-copy stall failed:
$out"
fi

# 4. THE REFUSAL (P34).
if (cd "$tmp" && PATH="$tmp/bin:$PATH" bash bin/docker compose -p dp up -d) 2>"$tmp/refusal.txt"; then
  fail "the stub ACCEPTED 'docker compose -p dp up -d'"
fi
grep -q "REFUSED an invocation the test did not fake" "$tmp/refusal.txt" || fail "stub refusal must be loud"
grep -q "compose -p dp up -d" "$ARGV_LOG" || fail "stub did not record refused argv"

echo "app-sh-start-test: OK (boot wait, dead container, login, scaffold, demo loaders, build wipe,"
echo "                       operator-dist reuse/reclaim/corruption, APP_PAGES_REHEARSAL=1,"
echo "                       custody contention/XDG/overrides/concurrency, bounded timeouts, strict stub)"
