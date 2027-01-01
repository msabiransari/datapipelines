#!/usr/bin/env bash
# container-scan.sh — Trivy scan of the container surface (DEVELOPMENT.md §10.2).
#
#   ./scripts/container-scan.sh           # config scan + image scan (builds the image)
#   ./scripts/container-scan.sh --config-only
#
# Tool: trivy, PINNED. Version verified 2026-08-15 against the GitHub releases
# API (aquasecurity/trivy, latest release). Install method: release tarball
# downloaded into the machine-level scanner cache (scan_tools_dir in
# scripts/lib/scan-tools.sh — shared by every checkout and worktree since #193;
# OUTSIDE build/ so `gradlew clean` does not force a re-download),
# SHA256-checked against the release's own checksums
# file, extracted into a private temp dir and PUBLISHED with
# scan_tools_publish_binary (828b): the binary is chmod 0755 BEFORE it is
# renamed into place, and a per-binary `<binary>.sha256` sidecar is published
# beside it — the per-run verification input (828b D3; trivy had NO per-run
# verification before). Bump by editing TRIVY_VERSION after verifying the new
# release the same way.
#
# Two scans:
#   1. CONFIG — Dockerfile misconfigurations. Exit 1 on any finding not
#      allowlisted in .trivyignore. NOTE: trivy 0.74 has no docker-compose
#      scanner (deploy/ yields "0 config files"), so compose files are not
#      covered — recorded in the 006 handback.
#   2. IMAGE — `docker build` the production image (needs only the bootJar,
#      built locally — no secrets/infra) and scan its packages. Known baseline
#      CVEs live in .trivyignore, each with a reason + date comment; anything
#      NOT ignored exits 1. We do not chase base-image CVE zero: a baseline
#      entry is added only with its triage reason.
#   3. THIRD-PARTY IMAGE — the egress proxy the deployment ships (#845), read
#      from its ONE pin in deploy/compose.yml (helm-check.sh pins the chart's
#      default to the same reference). An unpinned reference is a finding (exit 1).
#      Its baseline is .trivyignore.egress-proxy, read by this scan ONLY: a
#      suppression's reason is triaged against one image's exposure, so the
#      proxy's entries never hide the production image's findings (or back).
#
# Needs network on first run (trivy downloads its vulnerability DB to
# ~/.cache/trivy) and a running Docker daemon for the image scan.
#
# Exit codes: trivy's --exit-code 1 = findings not allowlisted — trivy's
# verdict exits are CAPTURED and re-exited deliberately (014/F1: a bare
# invocation under set -e fired the ERR trap on a real finding and replaced
# exit 1 with "tooling failure" exit 2);
# tooling/environment failures exit 2 (013/F1: unsupported OS/architecture,
# or the sourced scan-tools.sh helpers' download/verify failures — with
# errtrace set, also any unhandled failure inside install_trivy, 014/F2) —
# distinct from 1 so an install-side breakage never reads as a scan finding.

set -Eeuo pipefail
# -E/errtrace (014/F2): without it this trap is NOT inherited by shell
# functions, so install_trivy's unguarded mkdir/tar/mv/chmod died as a raw
# exit 1 — which in this contract means "trivy finding" (014/F2 proof:
# read-only .tools/ → "mkdir: Permission denied", exit 1).
# Any UNHANDLED tooling failure (docker build, bootJar, tar, …) exits 2,
# never a raw set -e death that would read as a trivy finding (013/F1).
# Handled failures (the docker-info check, the captured trivy verdicts)
# never fire this.
trap 'echo "container-scan: unexpected tooling failure at line $LINENO — no verdict" >&2; exit 2' ERR
cd "$(dirname "$0")/.."
ROOT="$PWD"
source "$ROOT/scripts/lib/scan-tools.sh"

TRIVY_VERSION="0.74.0"       # verified latest release, 2026-08-15
TOOL_DIR="$(scan_tools_dir trivy)"

os=$(uname -s)                    # Darwin | Linux
# trap - ERR inside the substitution (018/F3): errtrace makes the
# command-substitution subshell inherit this script's ERR trap, so
# scan_tools_arch's HANDLED `return 1` (unsupported arch) fires it and prints
# the spurious "unexpected tooling failure" line on exactly the path this
# guard exists to name. NB `set +E` there is NOT enough — the trap is
# inherited at fork time and stays SET in the subshell (proven: still fires;
# the parent's -E only governs further inheritance). Removing it in the
# subshell silences the line; the parent's trap is untouched; EXIT stays 2.
arch=$(trap - ERR; scan_tools_arch trivy) || { echo "container-scan: unsupported architecture $(uname -m)" >&2; exit 2; }
# trivy's asset names conflate OS and arch (macOS-ARM64, Linux-64bit, …): the
# ARCH token comes from scan_tools_arch (one map for all scanners, 012/F10);
# only the OS token is mapped here.
case "$os" in
  Darwin) os_token="macOS" ;;
  Linux)  os_token="Linux" ;;
  *) echo "container-scan: unsupported OS $os" >&2; exit 2 ;;
esac
asset="trivy_${TRIVY_VERSION}_${os_token}-${arch}.tar.gz"
BIN="$TOOL_DIR/trivy-${TRIVY_VERSION}-${os}-$(uname -m)"

install_trivy() (
  # Subshell: the exit releases the install lock on every path; the per-run
  # verification hook runs INSIDE this hold (828b D3).
  scan_tools_install_lock trivy
  # Re-check under the lock (828b D1): skip the redundant reinstall when
  # another installer published the binary while this caller waited. The skip
  # still runs the per-run verification hooks (in-hold): every ready call
  # verifies, warm or skipped or freshly installed.
  if trivy_cached; then
    echo "container-scan: trivy ${TRIVY_VERSION} appeared while this caller waited for the install lock — skipping the reinstall"
    local hook
    scan_tools_run_hooks "$@"
    return 0
  fi
  mkdir -p "$TOOL_DIR"
  # One-time cleanup of the pre-828b layout's shared, unversioned manifest
  # (it verified the tarball at install only; the per-binary sidecar replaces it).
  rm -f "$TOOL_DIR/checksums.txt"
  local base="https://github.com/aquasecurity/trivy/releases/download/v${TRIVY_VERSION}"
  echo "container-scan: installing trivy ${TRIVY_VERSION} (${asset})"
  scan_tools_download container-scan "$base/$asset" "$TOOL_DIR/$asset"
  scan_tools_download container-scan "$base/trivy_${TRIVY_VERSION}_checksums.txt" "$TOOL_DIR/$asset.checksums"
  scan_tools_verify_sha256 container-scan "$TOOL_DIR/$asset" "$TOOL_DIR/$asset.checksums" "$asset"
  # Extract into a private temp dir and publish from there (828b D2): the
  # tool dir never holds a half-extracted or non-executable binary, and the
  # published binary carries its own .sha256 sidecar for the per-run verify.
  local tmp
  tmp=$(mktemp -d "$TOOL_DIR/.tmp.XXXXXX")
  trap 'rm -rf "$tmp"' EXIT
  tar -xzf "$TOOL_DIR/$asset" -C "$tmp" trivy
  scan_tools_publish_binary container-scan "$tmp/trivy" "$BIN"
  rm -f "$TOOL_DIR/$asset" "$TOOL_DIR/$asset.checksums"
  scan_tools_prune container-scan trivy "$BIN"
  # The hooks run INSIDE the hold (828b D3).
  local hook
  scan_tools_run_hooks "$@"
)

# Cached = the binary AND its per-binary sidecar (828b): a binary without the
# sidecar beside it cannot be re-verified per run, so it is reinstalled rather
# than trusted.
trivy_cached() {
  [ -x "$BIN" ] && [ -f "$BIN.sha256" ]
}

# The per-run verification hook (828b D3; 828 r4 D2): runs INSIDE the per-tool
# install hold on every ready call, warm and cold. trivy had NO per-run verification
# before 828b.
trivy_verify_run() {
  scan_tools_verify_sidecar container-scan "$BIN"
}

# One entry point for install + per-run verification (828b D3; 828 r4 D2):
# warm and cold, the verification runs INSIDE the per-tool install hold; the
# scan below runs outside it.
scan_tools_ready container-scan trivy trivy_cached install_trivy trivy_verify_run

IGNORE_ARGS=()
[ -f "$ROOT/.trivyignore" ] && IGNORE_ARGS=(--ignorefile "$ROOT/.trivyignore")
PROXY_IGNORE_ARGS=()
[ -f "$ROOT/.trivyignore.egress-proxy" ] && PROXY_IGNORE_ARGS=(--ignorefile "$ROOT/.trivyignore.egress-proxy")

# trivy_verdict <stage-label> <captured-rc> — map trivy's CAPTURED exit to
# the published contract (014/F1): 0 = clean, 1 = findings not allowlisted
# (trivy's own output above is the finding report). Anything else is a
# trivy error, not a verdict → exit 2. Bare invocations under set -e used
# to fire the ERR trap on a REAL finding and replace its exit 1 with
# "tooling failure" (exit 2) — the same commit that introduced the trap
# inverted the contract it documented.
# KNOWN LIMIT (verified against trivy 0.74.0, 2026-08-18): trivy exits 1
# for FATAL errors too, so a FATAL lands in the 1 branch — loud (its FATAL
# line prints above) but misclassified; exit 2 can only catch codes ≠ 0/1.
trivy_verdict() {
  case "$2" in
    0) return 0 ;;
    1) echo "container-scan: $1 — findings not allowlisted (report above)." >&2; exit 1 ;;
    *) echo "container-scan: $1 — trivy exited $2 without a verdict (error, not findings)." >&2; exit 2 ;;
  esac
}

echo "== trivy $TRIVY_VERSION — config scan (Dockerfile, deploy/) =="
# Verdicts are CAPTURED and re-exited deliberately (014/F1) — never bare
# under set -e. Each target gets its own verdict WITH THE TARGET NAMED in
# the label (018/F5: both scans used to funnel into one "config scan"
# verdict, so a finding could not say which target produced it — while
# the comment claimed it could). The second scan only runs while the
# first is clean (trivy_verdict exits on any non-zero), preserving the
# pre-013 set -e semantics.
PAGES_STORE_IGNORE_ARGS=()
if [ -f "$ROOT/.trivyignore.pages-store" ]; then
  PAGES_STORE_IGNORE_ARGS=(--ignorefile "$ROOT/.trivyignore.pages-store")
fi

if [ "${1:-}" = "--pages-store-image" ]; then
  TARGET_IMAGE="${2:?--pages-store-image requires an image reference}"
  echo "== trivy $TRIVY_VERSION — config scan (modules/pages-store/Dockerfile, .trivyignore.pages-store) =="
  scan_rc=0
  "$BIN" config --exit-code 1 ${PAGES_STORE_IGNORE_ARGS[@]+"${PAGES_STORE_IGNORE_ARGS[@]}"} "$ROOT/modules/pages-store/Dockerfile" || scan_rc=$?
  trivy_verdict "config scan (modules/pages-store/Dockerfile)" "$scan_rc"
  if ! docker info > /dev/null 2>&1; then
    echo "container-scan: Docker daemon unavailable for --pages-store-image" >&2
    exit 2
  fi
  echo "== trivy $TRIVY_VERSION — image scan ($TARGET_IMAGE, .trivyignore.pages-store) =="
  scan_rc=0
  "$BIN" image --exit-code 1 ${PAGES_STORE_IGNORE_ARGS[@]+"${PAGES_STORE_IGNORE_ARGS[@]}"} "$TARGET_IMAGE" || scan_rc=$?
  trivy_verdict "image scan ($TARGET_IMAGE)" "$scan_rc"
  exit 0
fi

CADDY_IGNORE_ARGS=()
if [ -f "$ROOT/deploy/pages/caddy/.trivyignore" ]; then
  CADDY_IGNORE_ARGS=(--ignorefile "$ROOT/deploy/pages/caddy/.trivyignore")
fi

if [ "${1:-}" = "--caddy-image" ]; then
  CADDY_BASE_IMAGE=$(awk '/^FROM[[:space:]]+/ {print $2; exit}' "$ROOT/deploy/pages/caddy/Dockerfile")
  case "$CADDY_BASE_IMAGE" in
    *@sha256:*) ;;
    *) echo "container-scan: the Caddy fixture base image '$CADDY_BASE_IMAGE' is not pinned by digest." >&2; exit 1 ;;
  esac
  echo "== trivy $TRIVY_VERSION — config scan (deploy/pages/caddy/Dockerfile) =="
  scan_rc=0
  "$BIN" config --exit-code 1 ${CADDY_IGNORE_ARGS[@]+"${CADDY_IGNORE_ARGS[@]}"} "$ROOT/deploy/pages/caddy/Dockerfile" || scan_rc=$?
  trivy_verdict "config scan (deploy/pages/caddy/Dockerfile)" "$scan_rc"
  if ! docker info > /dev/null 2>&1; then
    echo "container-scan: Docker daemon unavailable for --caddy-image" >&2
    exit 2
  fi
  TARGET_IMAGE="${2:-}"
  if [ -z "$TARGET_IMAGE" ]; then
    echo "== building Caddy TLS fixture image (deploy/pages/caddy/Dockerfile) =="
    docker build -q -t datapipelines-pages-caddy:trivy-scan "$ROOT/deploy/pages/caddy" > /dev/null
    TARGET_IMAGE=$(docker image inspect datapipelines-pages-caddy:trivy-scan --format '{{.Id}}')
  fi
  echo "== trivy $TRIVY_VERSION — image scan (Caddy fixture $TARGET_IMAGE) =="
  scan_rc=0
  "$BIN" image --exit-code 1 ${CADDY_IGNORE_ARGS[@]+"${CADDY_IGNORE_ARGS[@]}"} "$TARGET_IMAGE" || scan_rc=$?
  trivy_verdict "image scan (Caddy fixture $TARGET_IMAGE)" "$scan_rc"
  exit 0
fi

scan_rc=0
"$BIN" config --exit-code 1 ${IGNORE_ARGS[@]+"${IGNORE_ARGS[@]}"} "$ROOT/Dockerfile" || scan_rc=$?
trivy_verdict "config scan (Dockerfile)" "$scan_rc"

if [ -f "$ROOT/modules/pages-store/Dockerfile" ]; then
  scan_rc=0
  "$BIN" config --exit-code 1 ${PAGES_STORE_IGNORE_ARGS[@]+"${PAGES_STORE_IGNORE_ARGS[@]}"} "$ROOT/modules/pages-store/Dockerfile" || scan_rc=$?
  trivy_verdict "config scan (modules/pages-store/Dockerfile)" "$scan_rc"
fi

if [ -f "$ROOT/deploy/pages/caddy/Dockerfile" ]; then
  scan_rc=0
  "$BIN" config --exit-code 1 ${CADDY_IGNORE_ARGS[@]+"${CADDY_IGNORE_ARGS[@]}"} "$ROOT/deploy/pages/caddy/Dockerfile" || scan_rc=$?
  trivy_verdict "config scan (deploy/pages/caddy/Dockerfile)" "$scan_rc"
fi

scan_rc=0
"$BIN" config --exit-code 1 ${IGNORE_ARGS[@]+"${IGNORE_ARGS[@]}"} "$ROOT/deploy" || scan_rc=$?
trivy_verdict "config scan (deploy/)" "$scan_rc"

if [ "${1:-}" = "--config-only" ]; then
  echo "container-scan: --config-only given; image scan skipped."
  exit 0
fi

if ! docker info > /dev/null 2>&1; then
  echo "container-scan: WARNING — Docker daemon unavailable; image scan SKIPPED." >&2
  exit 0
fi

echo "== building production image (bootJar + docker build) =="
./gradlew -q :modules:app:bootJar > /dev/null
docker build -q -t datapipelines:trivy-scan "$ROOT" > /dev/null

echo "== trivy $TRIVY_VERSION — image scan (datapipelines:trivy-scan) =="
scan_rc=0
"$BIN" image --exit-code 1 ${IGNORE_ARGS[@]+"${IGNORE_ARGS[@]}"} datapipelines:trivy-scan || scan_rc=$?
trivy_verdict "image scan" "$scan_rc"

# #845 — the egress proxy image, exactly as compose pins it (the `egress-proxy` service's `image:`).
EGRESS_PROXY_IMAGE=$(awk '/^  egress-proxy:$/ {in_service = 1; next}
  in_service && /^    image: / {print $2; exit}
  in_service && /^  [^ #]/ {exit}' "$ROOT/deploy/compose.yml")
if [ -z "$EGRESS_PROXY_IMAGE" ]; then
  echo "container-scan: deploy/compose.yml has no egress-proxy image — no verdict" >&2
  exit 2
fi
case "$EGRESS_PROXY_IMAGE" in
  *@sha256:*) ;;
  *) echo "container-scan: the egress proxy image '$EGRESS_PROXY_IMAGE' is not pinned by digest." >&2; exit 1 ;;
esac
echo "== trivy $TRIVY_VERSION — image scan ($EGRESS_PROXY_IMAGE) =="
scan_rc=0
"$BIN" image --exit-code 1 ${PROXY_IGNORE_ARGS[@]+"${PROXY_IGNORE_ARGS[@]}"} "$EGRESS_PROXY_IMAGE" || scan_rc=$?
trivy_verdict "image scan (egress proxy)" "$scan_rc"

# #1353 — DP Pages Host-allowlisting Caddy TLS fixture: verify digest pin, build, resolve exact image ID, and scan.
if [ -f "$ROOT/deploy/pages/caddy/Dockerfile" ]; then
  CADDY_BASE_IMAGE=$(awk '/^FROM[[:space:]]+/ {print $2; exit}' "$ROOT/deploy/pages/caddy/Dockerfile")
  case "$CADDY_BASE_IMAGE" in
    *@sha256:*) ;;
    *) echo "container-scan: the Caddy fixture base image '$CADDY_BASE_IMAGE' is not pinned by digest." >&2; exit 1 ;;
  esac
  echo "== building Caddy TLS fixture image (deploy/pages/caddy/Dockerfile) =="
  docker build -q -t datapipelines-pages-caddy:trivy-scan "$ROOT/deploy/pages/caddy" > /dev/null
  CADDY_BUILT_DIGEST=$(docker image inspect datapipelines-pages-caddy:trivy-scan --format '{{.Id}}')
  echo "== trivy $TRIVY_VERSION — image scan (Caddy fixture $CADDY_BUILT_DIGEST) =="
  scan_rc=0
  "$BIN" image --exit-code 1 ${CADDY_IGNORE_ARGS[@]+"${CADDY_IGNORE_ARGS[@]}"} "$CADDY_BUILT_DIGEST" || scan_rc=$?
  trivy_verdict "image scan (Caddy fixture $CADDY_BUILT_DIGEST)" "$scan_rc"
fi
