#!/usr/bin/env bash
# secret-scan.sh — secret scanning with gitleaks (DEVELOPMENT.md §10.2).
#
#   ./scripts/secret-scan.sh            # full history: gitleaks detect
#   ./scripts/secret-scan.sh --staged   # staged changes only: gitleaks protect --staged
#                                       # (this is what the pre-commit hook runs)
#
# Tool: gitleaks, PINNED. Version verified 2026-08-15 against the GitHub
# releases API (gitleaks/gitleaks, latest release). Install method: the release
# tarball is downloaded from the release page into the machine-level scanner
# cache (scan_tools_dir in scripts/lib/scan-tools.sh — shared by every checkout
# and worktree since #193; OUTSIDE build/ so `gradlew clean` does not force a
# re-download — and does not break offline commits: the pre-commit hook execs
# this script),
# SHA256-checked against the release's own checksums file, extracted into a
# private temp dir and PUBLISHED with scan_tools_publish_binary (828b): the
# binary is chmod 0755 BEFORE it is renamed into place, and a per-binary
# `<binary>.sha256` sidecar is published beside it. That sidecar is the
# per-run verification input: the binary is re-verified against it on every
# run, not only at install (828b D3 — gitleaks had NO per-run verification
# before; its release checksums.txt is a multi-platform manifest, not a
# per-binary file, so it cannot be cached beside one binary and re-used).
# Bump by editing GITLEAKS_VERSION after verifying the new release the same way.
#
# Allowlist: .gitleaks.toml at the repo root; every entry carries a reason +
# date comment (project rule).
#
# Exit code is gitleaks': 0 = clean, 1 = leaks found. Tooling/environment
# failures exit 2 (013/F1: unsupported architecture, or the sourced
# scan-tools.sh helpers' download/verify failures) — distinct from 1 so an
# install-side breakage never reads as "leaks found". The pre-commit hook
# blocks on ANY non-zero, so its behavior is unchanged.

set -Eeuo pipefail
# -E/errtrace (014/F2): the ERR trap must be inherited by shell functions —
# without it install_gitleaks' unguarded mkdir/tar/mv/chmod died as a raw
# exit 1 (which here means "leaks found"; 014/F2 proof: read-only .tools/
# → "mkdir: Permission denied", exit 1), and the pre-commit hook reported a
# secret leak that did not exist.
# Any UNHANDLED tooling failure exits 2, never a raw set -e death that would
# read as "leaks found" (013/F1). gitleaks itself runs via exec, replacing
# this process — its own exit codes are untouched by the trap.
trap 'echo "secret-scan: unexpected tooling failure at line $LINENO — no verdict" >&2; exit 2' ERR
cd "$(dirname "$0")/.."
ROOT="$PWD"
source "$ROOT/scripts/lib/scan-tools.sh"

GITLEAKS_VERSION="8.30.1"    # verified latest release, 2026-08-15
TOOL_DIR="$(scan_tools_dir gitleaks)"

os=$(uname -s | tr '[:upper:]' '[:lower:]')    # darwin | linux
# trap - ERR inside the substitution (018/F3): errtrace makes the
# command-substitution subshell inherit this script's ERR trap, so
# scan_tools_arch's HANDLED `return 1` (unsupported arch) fires it and prints
# the spurious "unexpected tooling failure" line on exactly the path this
# guard exists to name. NB `set +E` there is NOT enough — the trap is
# inherited at fork time and stays SET in the subshell (proven: still fires;
# the parent's -E only governs further inheritance). Removing it in the
# subshell silences the line; the parent's trap is untouched; EXIT stays 2.
arch=$(trap - ERR; scan_tools_arch x64) || { echo "secret-scan: unsupported architecture $(uname -m)" >&2; exit 2; }
BIN="$TOOL_DIR/gitleaks-${GITLEAKS_VERSION}-${os}-${arch}"

install_gitleaks() (
  # Subshell: the exit releases the install lock on every path; the per-run
  # verification hook runs INSIDE this hold (828b D3).
  scan_tools_install_lock gitleaks
  # Re-check under the lock (828b D1): skip the redundant reinstall when
  # another installer published the binary while this caller waited. The skip
  # still runs the per-run verification hooks (in-hold): every ready call
  # verifies, warm or skipped or freshly installed.
  if gitleaks_cached; then
    echo "secret-scan: gitleaks ${GITLEAKS_VERSION} appeared while this caller waited for the install lock — skipping the reinstall"
    local hook
    for hook in "$@"; do "$hook"; done
    return 0
  fi
  mkdir -p "$TOOL_DIR"
  # One-time cleanup of the pre-828b layout's shared, unversioned manifest
  # (it verified the tarball at install only; the per-binary sidecar replaces it).
  rm -f "$TOOL_DIR/checksums.txt"
  local base="https://github.com/gitleaks/gitleaks/releases/download/v${GITLEAKS_VERSION}"
  local asset="gitleaks_${GITLEAKS_VERSION}_${os}_${arch}.tar.gz"
  echo "secret-scan: installing gitleaks ${GITLEAKS_VERSION} (${asset})"
  scan_tools_download secret-scan "$base/$asset" "$TOOL_DIR/$asset"
  scan_tools_download secret-scan "$base/gitleaks_${GITLEAKS_VERSION}_checksums.txt" "$TOOL_DIR/$asset.checksums"
  scan_tools_verify_sha256 secret-scan "$TOOL_DIR/$asset" "$TOOL_DIR/$asset.checksums" "$asset"
  # Extract into a private temp dir and publish from there (828b D2): the
  # tool dir never holds a half-extracted or non-executable binary, and the
  # published binary carries its own .sha256 sidecar for the per-run verify.
  local tmp
  tmp=$(mktemp -d "$TOOL_DIR/.tmp.XXXXXX")
  trap 'rm -rf "$tmp"' EXIT
  tar -xzf "$TOOL_DIR/$asset" -C "$tmp" gitleaks
  scan_tools_publish_binary secret-scan "$tmp/gitleaks" "$BIN"
  rm -f "$TOOL_DIR/$asset" "$TOOL_DIR/$asset.checksums"
  scan_tools_prune secret-scan gitleaks "$BIN"
  # The hooks run INSIDE the hold (828b D3).
  local hook
  for hook in "$@"; do "$hook"; done
)

# Cached = the binary AND its per-binary sidecar (828b): a binary without the
# sidecar beside it cannot be re-verified per run, so it is reinstalled rather
# than trusted.
gitleaks_cached() {
  [ -x "$BIN" ] && [ -f "$BIN.sha256" ]
}

# The per-run verification hook (828b D3): runs INSIDE the install hold on the
# cold path and unlocked on the warm path — never while another installer can
# mutate the cache. gitleaks had NO per-run verification before 828b.
gitleaks_verify_run() {
  scan_tools_verify_sidecar secret-scan "$BIN"
}

scan_tools_ready secret-scan gitleaks_cached install_gitleaks gitleaks_verify_run

CONFIG_ARGS=()
[ -f "$ROOT/.gitleaks.toml" ] && CONFIG_ARGS=(--config "$ROOT/.gitleaks.toml")

if [ "${1:-}" = "--staged" ]; then
  exec "$BIN" protect --staged --redact ${CONFIG_ARGS[@]+"${CONFIG_ARGS[@]}"} "$ROOT"
else
  exec "$BIN" detect --redact ${CONFIG_ARGS[@]+"${CONFIG_ARGS[@]}"} "$ROOT"
fi
