#!/usr/bin/env bash
# vuln-scan.sh — dependency vulnerability scan (OSV-Scanner) over the committed
# Gradle lockfiles. See DEVELOPMENT.md §10.2.
#
#   ./scripts/vuln-scan.sh          # scan; see the EXIT CONTRACT below
#                                   # (0 clean / 1 findings / 2 error /
#                                   #  200 skipped-offline)
#
# Tool: osv-scanner, PINNED. Version verified 2026-08-15 against the GitHub
# releases API (google/osv-scanner, latest release). Install method: the
# release binary is downloaded from the release page into the MACHINE-level
# scanner cache (scan_tools_dir in scripts/lib/scan-tools.sh: $SCAN_TOOLS_DIR,
# else ${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines/tools — shared by every
# checkout and worktree, #193), SHA256-checked against the release's own
# osv-scanner_SHA256SUMS manifest, which is cached BESIDE the binary as
# "<binary>.SHA256SUMS", and RE-VERIFIED against that manifest on every run —
# not only at install — so a corrupted or swapped cached binary is refused
# (exit 2, both hashes printed) rather than trusted for being present. Bump by
# editing OSV_SCANNER_VERSION after verifying the new release the same way.
#
# The manifest is itself PINNED in-repo (#198): OSV_SCANNER_SUMS_SHA256 below
# is the SHA-256 of osv-scanner_SHA256SUMS for the pinned version, computed
# from a fresh download of the release page. The downloaded (or cached)
# manifest is checked against that pin BEFORE the manifest is used to verify
# the binary — every run, not only at install — so the old trust-on-first-use
# hole is closed: a compromised release page that swaps the binary fails the
# manifest verify, one that also swaps the manifest fails the pin, and either
# way the script exits 2 printing both hashes. Refresh the pin WITH the
# version, in one commit (DEVELOPMENT.md §10.2).
#
# Scope: every committed gradle.lockfile (root, modules, tests, buildSrc). The
# lockfiles ARE the resolved dependency set — scanning them covers direct and
# transitive artifacts exactly. gradle/verification-metadata.xml is derived from
# the same resolutions (same group:name:version set, plus checksums) and has no
# osv-scanner parser, so it adds nothing to scan.
#
# Ignores live in osv-scanner.toml at the repo root; every entry carries a
# reason + date comment (project rule).
#
# OFFLINE BEHAVIOUR: the scan needs network access to osv.dev. When the
# network is GENUINELY unreachable this script WARNS and exits 200
# ($SCAN_EXIT_OFFLINE from scripts/lib/scan-tools.sh, shared with gate.sh —
# never grep a log string: wording drift would convert a skip into an
# affirmative PASS). Fail-soft so an offline laptop is not a broken gate —
# the warning is printed so the skip is never silent. The preflight runs
# BEFORE any install attempt: a missing binary plus no network must still
# skip, not die on the install's curl.
#
# EXIT CONTRACT (012/F1 — the scanner's own exit codes are remapped INSIDE
# this script and never propagated raw; osv-scanner v2.5.0 exits 0/1/127/
# 128/129/130, and any future code in that shape must not silently re-mean
# "offline" the way the old raw exit 3 did):
#   0   scan ran, no findings
#   1   scan ran, vulnerabilities found (osv-scanner's 1)
#   2   scan did NOT reach a verdict: scanner error while online; the
#       preflight classified the environment as broken (curl missing, TLS/CA
#       failure); install-side failure of the pinned scanner (download
#       failure, missing checksum-manifest entry, SHA256 mismatch — a
#       tampered binary is a supply-chain failure, never a scan result;
#       #198: a manifest whose own hash does not match the in-repo pin is
#       the same refusal); unsupported platform; or no committed lockfiles
#       to scan. Fails the gate loudly with the cause named. (013/F1: these
#       paths used to exit 1, colliding with "vulnerabilities found".)
#   200 skipped: offline (fail-soft sentinel; connection-level failures only,
#       and a curl timeout only after a retry at a longer budget — 013/F2)

set -Eeuo pipefail
# -E/errtrace (014/F2): the ERR trap must be inherited by shell functions —
# without it install_osv_scanner's unguarded mkdir/chmod died as a raw
# exit 1 (which here means "vulnerabilities found"; 014/F2 proof: read-only
# .tools/ → "mkdir: Permission denied", exit 1).
# Any UNHANDLED tooling failure (mkdir, chmod, git, …) exits 2 with its line —
# never a raw set -e death whose status could collide with a verdict code
# (013/F1). Handled failures (|| , if, while conditions) never fire this.
trap 'echo "vuln-scan: unexpected tooling failure at line $LINENO — no verdict" >&2; exit 2' ERR
cd "$(dirname "$0")/.."
ROOT="$PWD"
source "$ROOT/scripts/lib/scan-tools.sh"

OSV_SCANNER_VERSION="v2.5.0"   # verified latest release, 2026-08-15
# #198 — the SHA-256 of osv-scanner_SHA256SUMS for the version above, computed
# 2026-09-25 from a fresh download of
#   https://github.com/google/osv-scanner/releases/download/v2.5.0/osv-scanner_SHA256SUMS
# (cross-checked against the machine cache's copy — both hash to this value).
# Refresh it WITH the version, in one commit (DEVELOPMENT.md §10.2).
OSV_SCANNER_SUMS_SHA256="524e212217433dfc5445518270a1a8017b5a9a886530df0413c5e20e06a33d3a"
TOOL_DIR="$(scan_tools_dir osv-scanner)"

os=$(uname -s | tr '[:upper:]' '[:lower:]')    # darwin | linux
# trap - ERR inside the substitution (018/F3): errtrace makes the
# command-substitution subshell inherit this script's ERR trap, so
# scan_tools_arch's HANDLED `return 1` (unsupported arch) fires it and prints
# the spurious "unexpected tooling failure" line on exactly the path this
# guard exists to name. NB `set +E` there is NOT enough — the trap is
# inherited at fork time and stays SET in the subshell (proven: still fires;
# the parent's -E only governs further inheritance). Removing it in the
# subshell silences the line; the parent's trap is untouched; EXIT stays 2.
arch=$(trap - ERR; scan_tools_arch amd64) || { echo "vuln-scan: unsupported architecture $(uname -m)" >&2; exit 2; }
BIN="$TOOL_DIR/osv-scanner-${OSV_SCANNER_VERSION}-${os}-${arch}"
# The release manifest, cached beside the binary it verifies (one per version,
# so a kept newer binary never gets checked against an older release's sums).
SUMS="$BIN.SHA256SUMS"
RELEASE_BASE="https://github.com/google/osv-scanner/releases/download/${OSV_SCANNER_VERSION}"
ASSET="osv-scanner_${os}_${arch}"

# #198 — the manifest's own integrity: the cached or freshly downloaded
# osv-scanner_SHA256SUMS must hash to the in-repo pin BEFORE it is used to
# verify the binary. A mismatch exits 2 printing both hashes (the tooling-
# failure status — never a verdict code) and deletes the manifest so the next
# online run re-downloads it rather than caching a bad one.
verify_manifest_pin() {
  local got
  got=$(shasum -a 256 "$SUMS" 2>/dev/null | awk '{print $1}') || true
  if [ "$got" != "$OSV_SCANNER_SUMS_SHA256" ]; then
    echo "vuln-scan: FAIL — osv-scanner_SHA256SUMS does not match the in-repo pin (pin=$OSV_SCANNER_SUMS_SHA256 got=$got); a swapped manifest is a supply-chain failure, not a scan result." >&2
    rm -f "$SUMS"
    exit 2
  fi
}

install_osv_scanner() (
  # Subshell: the exit releases the install lock on every path (828b D3 — the
  # per-run verification hooks run INSIDE this hold, passed in by
  # scan_tools_ready).
  scan_tools_install_lock osv-scanner
  # Re-check under the lock (828b D1): a caller that observed the cache cold
  # and committed to installing while another installer held the lock must
  # SKIP the redundant reinstall once it finally holds the lock — the second
  # download is the window a reader outside the lock can trip over. The skip
  # still runs the per-run verification hooks (in-hold): every ready call
  # verifies, warm or skipped or freshly installed.
  if osv_scanner_cached; then
    echo "vuln-scan: osv-scanner ${OSV_SCANNER_VERSION} appeared while this caller waited for the install lock — skipping the reinstall"
    local hook
    scan_tools_run_hooks "$@"
    return 0
  fi
  mkdir -p "$TOOL_DIR"
  echo "vuln-scan: installing osv-scanner ${OSV_SCANNER_VERSION} (${ASSET}) into $TOOL_DIR"
  # Mode 0755 on the PART file (828b D2): the binary is runnable the instant
  # it is published under its final name — no chmod-after-verify window for a
  # concurrent reader to exec into.
  scan_tools_download vuln-scan "$RELEASE_BASE/$ASSET" "$BIN" 0755
  scan_tools_download vuln-scan "$RELEASE_BASE/osv-scanner_SHA256SUMS" "$SUMS"
  # The manifest is checked against the in-repo pin BEFORE it is used to
  # verify the binary (#198): a release page that swaps BOTH cannot pass.
  verify_manifest_pin
  # Verified BEFORE the prune: a bad download must never cost the older
  # binary the prune would otherwise leave as the fallback.
  scan_tools_verify_sha256 vuln-scan "$BIN" "$SUMS" "$ASSET"
  scan_tools_prune vuln-scan osv-scanner "$BIN"
  # The hooks run INSIDE the hold (828b D3): the per-run verification can
  # never read a cache another installer is mutating.
  local hook
  scan_tools_run_hooks "$@"
)

# The per-run verification hooks (828b D3; 828 r4 D2): invoked INSIDE the
# per-tool install hold on every ready call — warm (scan_tools_ready's own
# hold) and cold (the installer's) — never while another installer can mutate
# the cache. The manifest is first
# checked against the in-repo pin (#198) — a swapped cached manifest cannot
# verify a swapped binary into a run. A mismatch prints both hashes, deletes
# the binary and exits 2 (no verdict — the contract's tooling-failure code; 1
# would read as findings).
osv_verify_run() {
  verify_manifest_pin
  scan_tools_verify_sha256 vuln-scan "$BIN" "$SUMS" "$ASSET"
}

# Installed = binary AND its manifest are both cached; a binary without the
# manifest beside it (the pre-#193 layout kept one shared SHA256SUMS) cannot be
# re-verified, so it is reinstalled rather than trusted.
osv_scanner_cached() {
  [ -x "$BIN" ] && [ -f "$SUMS" ]
}

# Fail-soft offline preflight: osv-scanner is useless without osv.dev.
# Runs BEFORE the install: offline + no cached binary must skip, not fail.
#
# Classification lives in scan_tools_classify_network (scripts/lib/
# scan-tools.sh, 013/F2): the old any-nonzero branch read every failure as
# "offline", so a broken CA store (curl 60/77) or a missing curl (127)
# skipped the scan forever with nobody told. The classifier prints
# online / offline / nocurl / broken:<rc>:
#   * offline — connection-level failures (5/6/7) or a DOUBLE timeout
#     (curl 28 once at 5s, retried at 20s, timed out again — a single 28
#     is a deadline, not proof of offline: reachable fully online behind a
#     cold DNS container or slow proxy) → GENUINELY offline → sentinel skip.
#   * online — any HTTP response counts (the root path answers 404, and a
#     proxy that ANSWERS means TCP+TLS work; if osv.dev is then blocked the
#     scan itself fails loudly as exit 2, not silently skipped).
#   * nocurl / broken:<rc> — environment breakage → FAIL LOUD, naming the
#     cause. Fail-soft is the exception that must be earned; every
#     unrecognised failure is loud.
net=$(scan_tools_classify_network vuln-scan https://api.osv.dev/)
case "$net" in
  online)
    : ;;
  offline)
    echo "vuln-scan: WARNING — osv.dev unreachable (offline, connection-level or double-timeout per the classifier above); vulnerability scan SKIPPED (fail-soft)." >&2
    if ! osv_scanner_cached; then
      # #193: name what a warm cache would have had, so the skip is diagnosable —
      # the next online run installs it once for every checkout on this machine.
      echo "vuln-scan: WARNING — no cached scanner either: missing $BIN (and/or $SUMS); would have downloaded $RELEASE_BASE/$ASSET" >&2
    fi
    exit "$SCAN_EXIT_OFFLINE"
    ;;
  nocurl)
    echo "vuln-scan: FAIL — curl is not installed (exit 127); cannot run the offline preflight at all. Install curl." >&2
    exit 2
    ;;
  *)
    echo "vuln-scan: FAIL — preflight to https://api.osv.dev/ classified as $net (TLS/CA/proxy breakage, not a connection-level offline state); scan NOT skipped." >&2
    exit 2
    ;;
esac

# One entry point for install + per-run verification (828b D3; 828 r4 D2):
# warm and cold, the verification runs INSIDE the per-tool install hold; the
# scan below runs outside it.
scan_tools_ready vuln-scan osv-scanner osv_scanner_cached install_osv_scanner osv_verify_run

lockfiles=()
while IFS= read -r f; do lockfiles+=("$f"); done < <(git ls-files -- 'gradle.lockfile' '**/gradle.lockfile')
if [ "${#lockfiles[@]}" -eq 0 ]; then
  # 013/F1: no lockfiles = nothing to scan = NO VERDICT, not "findings" —
  # exit 1 read to gate.sh's caller as vulnerabilities found.
  echo "vuln-scan: FAIL — no committed gradle.lockfile files found; there is nothing to scan (no verdict, not a clean result)." >&2
  exit 2
fi

args=()
for f in "${lockfiles[@]}"; do args+=("--lockfile=$ROOT/$f"); done

echo "vuln-scan: osv-scanner $OSV_SCANNER_VERSION over ${#lockfiles[@]} lockfile(s)"
# The scanner's exit is CAPTURED and remapped to this script's contract
# (012/F1): the old last-line raw propagation made "our offline sentinel" and
# "the scanner's own error N" the same namespace — an online result-error 3
# read as SKIPPED and the gate passed green. Only 0 and 1 mean the scan
# reached a verdict; everything else fails the gate loudly.
scan_exit=0
"$BIN" scan source --config="$ROOT/osv-scanner.toml" "${args[@]}" || scan_exit=$?
case "$scan_exit" in
  0) exit 0 ;;
  1) exit 1 ;;
  *)
    echo "vuln-scan: FAIL — osv-scanner exited $scan_exit while online (scanner error, not an offline skip; see the output above)." >&2
    exit 2
    ;;
esac
