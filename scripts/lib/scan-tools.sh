#!/usr/bin/env bash
# scripts/lib/scan-tools.sh — shared install machinery for the pinned scanner
# binaries (gitleaks, osv-scanner, trivy) and pinned render tools (helm,
# kubeconform). SOURCED, not executed, by vuln-scan.sh / secret-scan.sh /
# container-scan.sh / helm-check.sh after they set $ROOT:
#
#   source "$ROOT/scripts/lib/scan-tools.sh"
#
# Install root (scan_tools_root below): MACHINE-level, shared by every checkout
# and worktree — `$SCAN_TOOLS_DIR` when set, else
# `${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines/tools`. The 006 layout
# installed into build/tools/, which `gradlew clean` (gate.sh cycle 1)
# deletes: every gate run re-downloaded ~50MB, and after any clean an offline
# developer could not COMMIT — the pre-commit hook execs secret-scan.sh, whose
# curl install died under `set -e` with a near-silent diagnostic. The 013
# layout moved to `$ROOT/.tools/`, which survives clean but is PER CHECKOUT:
# every lane worktree started cold, so a GitHub outage (#193, 2026-09-21: the
# SHA256SUMS download answered 504 in the worktree while the main checkout's
# cached binary scanned clean) turned a green build into a red gate. One
# cache per machine means a binary downloaded once is verified and reused
# everywhere; `SCAN_TOOLS_DIR=./.tools` restores the per-checkout layout
# explicitly (relative paths resolve against $ROOT). Install failures name
# the URL.

# vuln-scan exit contract, defined ONCE so the producer (vuln-scan.sh) and the
# consumer (gate.sh) can never drift apart (012/F1). osv-scanner's own exit
# codes (v2.5.0, cmd/osv-scanner/internal/cmd/run.go) are 0/1/127/128/129/130
# and may change with any bump — the sentinel therefore lives OUTSIDE both
# that set and the shell's reserved band (126 perm-denied, 127 not-found,
# 128+N signal deaths). vuln-scan.sh NEVER propagates a scanner exit raw.
# Full contract: 0 = clean · 1 = findings · 2 = scan error / broken
# environment (fails the gate, cause named) · 200 = skipped offline (fail-soft).
SCAN_EXIT_OFFLINE=200

# Tooling-failure exit code shared by every script that sources this lib
# (013/F1): the helpers below exit 2 on download/verify failure so an
# install-side breakage (including a TAMPERED binary failing its SHA256
# check) can never surface as exit 1 — which in the scanners' contracts
# means "findings" (vuln-scan: vulnerabilities found; secret-scan: leaks
# found). A supply-chain failure must read as "no verdict", never as a scan
# result. Because these helpers are sourced, their exit terminates the
# calling script directly.
SCAN_EXIT_BROKEN=2

# The cold status of scan_tools_ready's hold (828 r4 D2): the cached-state
# check found a miss, and nothing else. It never leaves scan_tools_ready.
SCAN_READY_COLD=3

# scan_tools_classify_network <script> <url> [first-budget] [retry-budget]
# Offline preflight CLASSIFIER (013/F2): prints exactly one of
#   online | offline | nocurl | broken:<rc>
# Policy — "fail-soft is the exception that must be earned":
#   * curl 0                                    → online
#   * curl 5/6/7 (resolve/proxy/refuse)         → offline — connection-level
#   * curl 28 (whole-operation deadline: DNS+TCP+TLS+first byte) is the ONE
#     ambiguous code — a slow proxy, cold-DNS container, or loaded box hits it
#     while fully online — so it gets ONE retry at a materially longer budget
#     (default 5s → 20s); only a SECOND failure (any connection-level code)
#     earns "offline". A single 28 therefore can no longer silently skip a
#     scan that would have run (013/F2's false-PASS).
#   * curl 127                                  → nocurl (caller fails loudly)
#   * anything else (35/60/77 TLS/CA, …)        → broken:<rc> (caller fails loudly)
scan_tools_classify_network() {
  local script="$1" url="$2" first="${3:-5}" retry="${4:-20}" rc
  curl -s --max-time "$first" -o /dev/null "$url" || rc=$?
  case "${rc:-0}" in
    0) echo online ;;
    28)
      echo "$script: preflight timed out after ${first}s (curl 28 — deadline, not proof of offline); retrying once with a ${retry}s budget…" >&2
      rc=0
      curl -s --max-time "$retry" -o /dev/null "$url" || rc=$?
      case "${rc:-0}" in
        0)      echo online ;;
        5|6|7|28) echo "offline" ;;
        127)    echo nocurl ;;
        *)      echo "broken:$rc" ;;
      esac
      ;;
    5|6|7) echo offline ;;
    127)   echo nocurl ;;
    *)     echo "broken:$rc" ;;
  esac
}

# scan_tools_root — the machine-level scanner cache (header). `$SCAN_TOOLS_DIR`
# wins when set (a relative value is taken from $ROOT, so `./.tools` is the
# old per-checkout layout); the default follows the XDG cache convention so
# CI, which sets nothing, caches under the runner's $HOME.
scan_tools_root() {
  if [ -n "${SCAN_TOOLS_DIR:-}" ]; then
    case "$SCAN_TOOLS_DIR" in
      /*) echo "$SCAN_TOOLS_DIR" ;;
      *)  echo "$ROOT/$SCAN_TOOLS_DIR" ;;
    esac
  else
    echo "${XDG_CACHE_HOME:-$HOME/.cache}/datapipelines/tools"
  fi
}

# scan_tools_dir <name> — where scanner <name> (gitleaks|osv-scanner|trivy) lives.
scan_tools_dir() {
  echo "$(scan_tools_root)/$1"
}

# scan_tools_arch <style> — map `uname -m` to the arch token a tool's release
# assets use. Styles: "amd64" (osv-scanner), "x64" (gitleaks names its amd64
# assets x64), "trivy" (trivy calls them 64bit / ARM64). trivy's asset names
# conflate OS and arch (macOS-ARM64, Linux-64bit, …), so container-scan.sh
# still maps the OS token itself — but the ARCH mapping lives HERE, once
# (012/F10: container-scan.sh carried a private arch case before). linux
# reports aarch64 where assets say arm64 — without this map the download 404s
# under `curl -f`.
scan_tools_arch() {
  local style="$1" raw
  raw=$(uname -m)
  case "$style:$raw" in
    amd64:x86_64)              echo amd64 ;;
    amd64:aarch64|amd64:arm64) echo arm64 ;;
    x64:x86_64)                echo x64 ;;
    x64:aarch64|x64:arm64)     echo arm64 ;;
    trivy:x86_64)              echo 64bit ;;
    trivy:aarch64|trivy:arm64) echo ARM64 ;;
    *) return 1 ;;
  esac
}

# scan_tools_download <script-name> <url> <dest> [mode]
# curl wrapper whose failure diagnostic NAMES the URL — a bare `curl -sfL`
# under `set -euo pipefail` dies with no message, which inside the pre-commit
# hook reads as a silent commit failure and trains people toward --no-verify.
# The optional <mode> is set on the PART file (private: `.part.$BASHPID` in
# the destination directory) BEFORE the rename that publishes it (828 r4 D1),
# so the instant <dest> exists under its final name it is already runnable: a
# reader can never observe a published-but-not-executable binary (the 644
# window at the rename the 828b review observed). The rename is the one
# publication step. chmod/mv failure removes the part file and is a named
# no-verdict exit, never a silent half-publish.
scan_tools_download() {
  local script="$1" url="$2" dest="$3" mode="${4:-}"
  local part="$dest.part.$BASHPID"
  if ! curl -sfL "$url" -o "$part"; then
    rm -f "$part"
    echo "$script: FAILED to download:" >&2
    echo "  $url" >&2
    echo "  (network unreachable, or no release asset for this platform — see scan_tools_arch)" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
  if [ -n "$mode" ] && ! chmod "$mode" "$part"; then
    rm -f "$part"
    echo "$script: no verdict — cannot chmod $part to $mode before publishing $dest" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
  if ! mv -f "$part" "$dest"; then
    rm -f "$part"
    echo "$script: no verdict — cannot publish $dest" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
}

# scan_tools_publish_binary <script> <src> <dest> (828b D2)
# Publish a binary (typically tar-extracted) so it is RUNNABLE AT PUBLICATION:
# chmod 0755 on the source, derive a `<src>.sha256` sidecar in sha256sum text
# format ("hash␉␉basename" — what scan_tools_verify_sha256's field match reads)
# whose basename is the PUBLISHED file's (828 r4 D3: the name
# scan_tools_verify_sidecar asks for — gitleaks and trivy extract `gitleaks` /
# `trivy` and publish a versioned name), then rename binary and sidecar into
# place: two renames, so the pair is not atomic; a reader is protected by
# going through scan_tools_ready, which verifies inside the per-tool hold.
# Callers extract into a private temp dir and publish from there, so nothing
# under the tool dir is ever observable half-written, and nothing is published
# non-executable. The sidecar gives every later run a per-binary verification
# input that pairs the hash with THIS binary (a shared unversioned manifest
# cannot).
scan_tools_publish_binary() {
  local script="$1" src="$2" dest="$3"
  if ! chmod 0755 "$src"; then
    echo "$script: no verdict — cannot chmod the extracted binary $src" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
  local hash sidecar="$src.sha256"
  hash=$(shasum -a 256 "$src") || {
    echo "$script: no verdict — cannot hash the extracted binary $src" >&2
    exit "$SCAN_EXIT_BROKEN"
  }
  printf '%s  %s\n' "${hash%% *}" "${dest##*/}" > "$sidecar"
  if ! mv -f "$src" "$dest"; then
    echo "$script: no verdict — cannot publish $dest" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
  if ! mv -f "$sidecar" "$dest.sha256"; then
    echo "$script: no verdict — cannot publish $dest.sha256" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
}

# scan_tools_verify_sidecar <script> <file> (828b D2)
# Verify <file> against the per-binary sidecar `scan_tools_publish_binary`
# wrote beside it (`<file>.sha256`). This is the per-run verification input
# for tar-extracted binaries whose release manifest is not per-binary.
scan_tools_verify_sidecar() {
  local script="$1" file="$2"
  scan_tools_verify_sha256 "$script" "$file" "$file.sha256" "${file##*/}"
}

# scan_tools_run_hooks [verify-hook...] (828 r4 D2) — the ONE hook runner,
# used on every path that runs hooks (the ready helper's warm path, and every
# installer's skip and fresh paths). Each hook runs in its own subshell and its
# status is read here: the first failure exits 2 and no later hook runs. A
# hook that RETURNS non-zero fails like one that exits — the caller's `set -e`
# is not relied on, because it is off whenever the caller tested the call
# (`scan_tools_ready … && "$bin"`), in every function and subshell it reaches.
scan_tools_run_hooks() {   # each hook in its own subshell, its status read here; the first failure exits 2, no later hook runs
  local hook
  for hook in "$@"; do ( "$hook" ) || exit "$SCAN_EXIT_BROKEN"; done
}

# scan_tools_ready <script> <tool> <cached-fn> <install-fn> [verify-hook...]
# (828b D3; contract 828 r4 D2) — the one entry point for "is the tool usable,
# and may I execute it". It returns 0, or the shell exits: no caller can pass
# over a failure.
#   * Every call takes the per-tool install lock of <tool> (the token its
#     installer passes to scan_tools_install_lock), and only then evaluates
#     <cached-fn>, in its own subshell: 0 = cached, 1 = a miss (cold), any
#     other status = a tooling failure (exit 2, nothing installed or run).
#   * Warm: the verify-hooks run INSIDE that hold (scan_tools_run_hooks), and
#     the hold's subshell ends, releasing the lock, before this returns.
#   * Cold: the hold ends first (a fresh descriptor on a lock this process
#     still holds would wait 120 s and exit 2), then <install-fn> runs with the
#     hooks as arguments: a subshell that takes the same lock itself, RE-CHECKS
#     <cached-fn> under it (828b D1: a caller that queued behind another
#     installer skips the redundant reinstall), installs if still cold, and
#     runs the hooks inside its own hold on both paths.
#   * A lock wait that times out (120 s per acquisition; a cold call can wait
#     twice), a predicate error, a failing hook or a failing installer exits 2
#     (the installer's own status where `set -e` is off).
# Execution of the tool stays OUTSIDE every hold: callers exec after this
# returns. The call lines in the scanner scripts are bare statements, never
# inside `if`, `&&` or `||` (the installers' bodies rely on `set -e`).
scan_tools_ready() {
  local script="$1" tool="$2" cached_fn="$3" install_fn="$4"
  shift 4
  local rc=0 prc irc
  ( scan_tools_install_lock "$tool"                      # exits 2 by itself when the wait times out
    prc=0; ( "$cached_fn" ) || prc=$?                    # evaluated only after the lock is held
    case "$prc" in
      0) ;;                                              # cached
      1) exit "$SCAN_READY_COLD" ;;                      # a miss, and nothing else, is cold
      *) echo "$script: no verdict — the cached-state check $cached_fn failed with status $prc" >&2
         exit "$SCAN_EXIT_BROKEN" ;;                     # a predicate that errors is a tooling failure: no install
    esac
    scan_tools_run_hooks "$@"
    exit 0
  ) || rc=$?                                             # the subshell's end releases the hold on every path
  case "$rc" in
    0) return 0 ;;
    "$SCAN_READY_COLD")
      "$install_fn" "$@"; irc=$?                         # a bare call: the installer's body keeps the caller's `set -e`, as today
      [ "$irc" -eq 0 ] || exit "$irc"                    # reached only where `set -e` is off (a tested call): still no return
      return 0 ;;
    *) exit "$SCAN_EXIT_BROKEN" ;;                       # no install, no execution
  esac
}

# Call inside an installer subshell: its exit closes the descriptor on every path.
# Keep the inode: unlinking a lock would let another installer bypass its holder.
scan_tools_install_lock() {
  local dir
  dir=$(scan_tools_dir "$1")
  mkdir -p "$dir" || exit "$SCAN_EXIT_BROKEN"
  if ! command -v flock >/dev/null; then
    echo "$1: no verdict — flock (util-linux) is required for installs" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
  exec {scan_install_fd}>"$dir/.install.lock" || exit "$SCAN_EXIT_BROKEN"
  if ! flock -w 120 "$scan_install_fd"; then
    echo "$1: no verdict — install lock timed out after 120s: $dir/.install.lock" >&2
    exit "$SCAN_EXIT_BROKEN"
  fi
}

# scan_tools_ver_lt <a> <b> — numeric dotted-version comparison, returns 0
# if a < b, 1 if a >= b, 2 if either version is not numeric-dot-separated
# (caller treats "incomparable" as "do not delete" — conservative).
scan_tools_ver_lt() {
  local a="${1#v}" b="${2#v}" i p q
  local IFS=.
  local -r xa=($a) xb=($b)
  local n=$(( ${#xa[@]} > ${#xb[@]} ? ${#xa[@]} : ${#xb[@]} ))
  for ((i = 0; i < n; i++)); do
    p="${xa[i]:-0}"; q="${xb[i]:-0}"
    [[ "$p" =~ ^[0-9]+$ && "$q" =~ ^[0-9]+$ ]] || return 2
    (( p < q )) && return 0
    (( p > q )) && return 1
  done
  return 1
}

# scan_tools_prune <script> <tool> <keep-binary>
# Remove GENUINE SUPERSESSIONS of <tool>: same platform, strictly OLDER
# version than the just-installed <keep-binary> (013/F5). The old form
# globbed "<tool>-*" and deleted everything not string-equal to keep —
# version- and platform-blind. Two failure shapes that made offline commits
# impossible: (1) checking out a state pinning an OLDER version ran its
# installer, which pruned the NEWER binary — switching back OFFLINE left
# `[ -x "$BIN" ]` false and the install's curl dead (pre-commit hook blocks
# every commit); (2) a shared checkout used from two platforms (Rosetta
# x86_64 vs native arm64 — container-scan names its binaries with raw
# `uname -m`) deleted the other platform's working binary. Pruning only
# older same-platform versions keeps both safe: a temporary downgrade never
# destroys the newer binary, and cross-platform binaries always coexist.
# Still prunes only on install — a failed download/verify never deletes the
# working binary it would fall back to.
#
# Name grammar: "<tool>-<version>-<os>-<arch>" (os/arch tokens are
# tool-specific; the platform is taken as everything after the version, so
# the function stays agnostic of each tool's token style). Versions with a
# dash would break the parse — none of the three pins has one; a non-numeric
# version token marks the file incomparable → KEPT, never deleted.
scan_tools_prune() {
  local script="$1" tool="$2" keep="$3" removed=0 f
  # NB: one declaration per line — `local a=x b=$a` expands $a BEFORE a is
  # assigned (all args of one local are expanded first), yielding "".
  local base="${keep##*/}"
  local rest="${base#"$tool"-}"
  local keep_ver="${rest%%-*}"
  local platform="${rest#*"-"}"
  if [ -z "$keep_ver" ] || [ "$platform" = "$rest" ]; then
    echo "$script: prune skipped — cannot parse platform from $base (name grammar changed?)" >&2
    return 0
  fi
  for f in "$(scan_tools_dir "$tool")"/"$tool"-*-"$platform"; do
    [ -e "$f" ] || continue
    [ "$f" = "$keep" ] && continue
    local frec="${f##*/}"
    local fver="${frec#"$tool"-}"
    fver="${fver%%-*}"
    if scan_tools_ver_lt "$fver" "$keep_ver"; then
      # A binary's sidecars (vuln-scan caches the release manifest beside it as
      # "<binary>.SHA256SUMS") go with it; `-f` makes an unmatched glob harmless.
      rm -f "$f" "$f".*
      removed=$((removed + 1))
    else
      echo "$script: keeping $frec (same platform, not older than installed $keep_ver — or version not comparable)" >&2
    fi
  done
  if [ "$removed" -gt 0 ]; then
    echo "$script: pruned $removed superseded $tool binary(ies) for platform $platform from $(scan_tools_dir "$tool")"
  fi
  return 0
}

# scan_tools_verify_sha256 <script-name> <file> <sums-file> <asset-name>
# Verify <file> against the release's own checksum manifest. On mismatch (or
# no manifest entry) delete the file and exit 2 (013/F1): a tampered or
# corrupted binary is a supply-chain failure, NOT a scan verdict — exit 1
# would read as "findings"/"leaks" in the callers' published contracts.
scan_tools_verify_sha256() {
  local script="$1" file="$2" sums="$3" asset="$4"
  local want got
  # Fixed-string field match over BOTH manifest formats (012/F9): text mode
  # "hash  asset" ($2 == asset) and binary mode "hash *asset" ($2 == "*asset").
  # Field comparison, not a `grep "  $asset$"` regex: the old form broke on a
  # single-space separator or an asterisk (yielding want=none and DELETING a
  # valid download on the next version bump), and interpolated asset names
  # could act as BRE patterns.
  want=$(awk -v a="$asset" '$2 == a || $2 == "*" a {print $1}' "$sums" 2>/dev/null || true)
  # `|| true`: under the callers' `set -euo pipefail` a failed shasum
  # (missing file) must fall through to the named exits below — a raw set -e
  # death would leak shasum's exit 1, colliding with "findings" (caught
  # empirically in the 013/F1 proof run).
  got=$(shasum -a 256 "$file" 2>/dev/null | awk '{print $1}') || true
  if [ -z "$want" ]; then
    echo "$script: asset '$asset' not found in manifest $sums — refusing to run an unverified binary." >&2
    rm -f "$file"
    exit "$SCAN_EXIT_BROKEN"
  fi
  if [ "$want" != "$got" ]; then
    echo "$script: SHA256 mismatch for $asset (want=$want got=$got)" >&2
    rm -f "$file"
    exit "$SCAN_EXIT_BROKEN"
  fi
}

# Fixture-only server and cache; no installer URL or verification pin is
# overridden. Four NAMED cases (828b), each forcing its interleaving through
# server-side holds (never by hoping for a race):
#   concurrent-installs  — the retained two-caller race (#828): both callers
#                          install through the lock, both exit 0, the published
#                          binary is byte-identical to the fixture.
#   reader-outside-lock  — while a second installer holds the lock mid-install,
#                          the first caller's reader phase (per-run verify and
#                          exec) must still see a runnable binary.
#   publish-is-runnable  — from the moment the binary exists under its final
#                          name until the install completes, a concurrent reader
#                          must never observe it non-executable.
#   verify-under-lock    — a lock-holding installer whose verify FAILS must not
#                          destroy cache state that another caller's per-run
#                          verify then trips over.
scan_tools::self_test() (
  set -euo pipefail
  local scratch server_pid url bin attempt i trial first second rc1 rc2 mode m counts_base fixture_key markers
  scratch=$(mktemp -d)
  server_pid=
  trap 'if [ -n "$server_pid" ]; then kill "$server_pid" 2>/dev/null || true; wait "$server_pid" 2>/dev/null || true; fi; rm -rf "$scratch"' EXIT
  export SCAN_TOOLS_DIR="$scratch/cache"
  # The private cache root (828 r4, C): with SCAN_TOOLS_DIR lost, the lookup
  # falls back to $XDG_CACHE_HOME — here a directory of this self-test's own,
  # so an escape can never reach the machine's real scanner cache. Exported
  # before any path lookup; cache_root_check asserts it after the cases.
  export XDG_CACHE_HOME="$scratch/xdg"
  mkdir -p "$XDG_CACHE_HOME"
  python3 - "$scratch" <<'PY' &
import hashlib
import http.server
import pathlib
import sys
import time

root = pathlib.Path(sys.argv[1])
payload = b'#!/bin/sh\necho fixture-ok\n' + b'# fixture\n' * 210000
(root / 'expected').write_text(hashlib.sha256(payload).hexdigest())
good_sums = (hashlib.sha256(payload).hexdigest() + '  fixture\n').encode()
bad_sums = ('0' * 64 + '  fixture\n').encode()


def count(kind, key):
    with open(root / 'counts', 'a') as f:
        f.write(f'{kind} {key}\n')


def sums_seen():
    try:
        with open(root / 'counts') as f:
            return sum(1 for line in f if line.startswith('sums '))
    except OSError:
        return 0


class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self) -> None:
        if self.path == '/sums':
            n = sums_seen() + 1
            count('sums', str(n))
            if self.arm_fires('sums-hold-at', n):
                # Park the installer mid-download (it holds the lock): the
                # request does not complete until the case touches 'release'
                # (or a 15s deadline passes, so a stuck case fails loudly
                # instead of hanging).
                (root / 'manifest-held').touch()
                deadline = time.monotonic() + 15
                while not (root / 'release').exists() and time.monotonic() < deadline:
                    time.sleep(0.01)
                if not (root / 'release').exists():
                    # The deadline is a failure, never a release: every case
                    # that arms a hold reads this marker before its asserts.
                    (root / 'hold-expired').touch()
            body = good_sums
            if self.arm_fires('sums-bad-at', n):
                (root / 'bad-served').touch()
                body = bad_sums
            self.send_response(200)
            self.end_headers()
            self.wfile.write(body)
            return
        key = self.path.strip('/')
        count('binary', key)
        marker = root / ('started-' + key)
        second = marker.exists()
        marker.touch()
        self.send_response(200)
        self.send_header('Content-Length', str(len(payload)))
        self.end_headers()
        for offset in range(0, len(payload), 65536):
            self.wfile.write(payload[offset:offset + 65536])
            self.wfile.flush()
            time.sleep(0.02 if second else 0.001)
        (root / ('ready-' + key)).touch()

    def arm_fires(self, name, n):
        try:
            return n >= int((root / name).read_text().strip())
        except OSError:
            return False

    def log_message(self, format: str, *args: object) -> None:
        pass

with http.server.ThreadingHTTPServer(('127.0.0.1', 0), Handler) as server:
    (root / 'port').write_text(str(server.server_port))
    server.serve_forever()
PY
  server_pid=$!
  for attempt in {1..500}; do
    if [ -f "$scratch/port" ]; then break; fi
    kill -0 "$server_pid" || exit 1
    sleep 0.01
  done
  [ -f "$scratch/port" ] || { echo 'scan-tools self-test: server startup timed out'; exit 1; }
  url="http://127.0.0.1:$(cat "$scratch/port")"

  sums_seen_bash() {
    local n=0
    if [ -f "$scratch/counts" ]; then
      n=$(grep -c '^sums ' "$scratch/counts") || n=0
    fi
    echo "$n"
  }
  # Arms are ORDINAL thresholds over the shared manifest-request count, so a
  # case always arms "its own Nth manifest request" no matter what earlier
  # cases already fetched.
  arm_sums_hold() { echo "$(( $(sums_seen_bash) + $1 ))" > "$scratch/sums-hold-at"; }
  arm_sums_bad() { echo "$(( $(sums_seen_bash) + $1 ))" > "$scratch/sums-bad-at"; }
  disarm_arms() {
    rm -f "$scratch/sums-hold-at" "$scratch/sums-bad-at" "$scratch/manifest-held" \
      "$scratch/bad-served" "$scratch/release" "$scratch/hold-expired"
  }
  fresh_case() {
    export SCAN_TOOLS_DIR="$scratch/cache/$1"
    bin="$(scan_tools_dir fixture)/fixture-1.0-linux-amd64"
    fixture_key=binary
    # Markers are never reused: every handshake marker the SHELL side writes
    # lives in a new, empty directory per case (or per trial).
    markers=$(mktemp -d "$scratch/markers.XXXXXX")
    disarm_arms
    rm -f "$scratch"/started-* "$scratch"/ready-* "$scratch/hold-probe"
    counts_base=0
    if [ -f "$scratch/counts" ]; then
      counts_base=$(wc -l < "$scratch/counts")
    fi
  }
  wait_marker() {
    local f="$1" i
    for i in {1..1500}; do
      if [ -f "$f" ]; then return 0; fi
      sleep 0.01
    done
    echo "scan-tools self-test: handshake timeout waiting for $f" >&2
    return 1
  }
  fail_case() {
    echo "scan-tools self-test: case $1 FAIL — $2" >&2
    exit 1
  }
  # A tooling failure (a handshake timeout, a probe error, a failed setup step)
  # is never a verdict: it is named as such and fails the case.
  tooling_fail() {
    echo "scan-tools self-test: case $1 FAIL (tooling, not a verdict) — $2" >&2
    exit 1
  }

  # The install shape the FIXED installers use (828b): lock, re-check under
  # the lock (D1 — skip the redundant reinstall), download the binary with
  # mode 0755 so it is runnable AT publication (D2), download the manifest,
  # verify, prune, then run the per-run verification hook INSIDE the hold
  # (D3). The optional argument is the served binary key; concurrent-installs
  # uses per-trial keys so each trial's first download is identifiable in the
  # request counts.
  # The hold probe (828 r4): ONE word on stdout, from a fresh descriptor and
  # `flock -n -E 42` — `unlocked` (status 0; closing the descriptor releases
  # it again), `locked` (42: somebody holds the lock right now, and nothing
  # else), `probe-error <what>` (the descriptor did not open, or any other
  # status). With ONE caller `locked` is that caller's own hold; with two it
  # can be the other's, so a probe line is evidence only in a one-caller phase.
  probe_lock() {
    local probe_fd lock prc=0
    lock="$(scan_tools_dir fixture)/.install.lock"
    if ! { exec {probe_fd}>"$lock"; } 2>/dev/null; then
      echo "probe-error cannot open $lock"
      return 0
    fi
    command flock -n -E 42 "$probe_fd" || prc=$?
    exec {probe_fd}>&-
    case "$prc" in
      0) echo unlocked ;;
      42) echo locked ;;
      *) echo "probe-error flock status $prc" ;;
    esac
  }
  hold_probe() {
    probe_lock >> "$scratch/hold-probe"
  }
  fixture_verify_run() {
    hold_probe
    scan_tools_verify_sha256 self-test "$bin" "$bin.sums" fixture
  }
  fixture_install() (
    set -euo pipefail
    # The served key comes from fixture_key (set per case/trial), NOT from an
    # argument: scan_tools_ready forwards the verification HOOKS as the
    # installer's arguments, so a positional key would collide with them.
    local key="${fixture_key:-binary}" hook
    scan_tools_install_lock fixture
    if fixture_ready; then
      echo "self-test: fixture appeared while this caller waited for the install lock — skipping the reinstall"
      scan_tools_run_hooks "$@"
      return 0
    fi
    scan_tools_download self-test "$url/$key" "$bin" 0755
    scan_tools_download self-test "$url/sums" "$bin.sums"
    sleep 0.15
    scan_tools_verify_sha256 self-test "$bin" "$bin.sums" fixture
    scan_tools_prune self-test fixture "$bin"
    scan_tools_run_hooks "$@"
    [ "$("$bin")" = fixture-ok ]
  )
  fixture_ready() {
    [ -x "$bin" ] && [ -f "$bin.sums" ]
  }
  # The ONE adapter through which every self-test call of the ready helper
  # goes (fixture_main included), so a signature change is one token here.
  ready_call() { scan_tools_ready self-test fixture "$@"; }
  # The main-flow caller shape, mirroring the scripts' fixed flow: install or
  # verify via scan_tools_ready, then execute the tool OUTSIDE the hold. The
  # caller's exit code is the exec's (a 126 here means a non-runnable
  # publish slipped through).
  fixture_main() (
    set -euo pipefail
    ready_call fixture_ready fixture_install fixture_verify_run
    "$bin"
  )

  # Per-case window over the SHARED request-count file (the fixture server
  # accumulates across cases): assertions count only lines added by this case.
  counts_base=0
  counts_in_case() {
    tail -n "+$((counts_base + 1))" "$scratch/counts" 2>/dev/null | grep -c "$1" || true
  }

  # Named case: concurrent-installs (#828, retained). Two concurrent installs
  # of the SAME pinned version: the first downloads and publishes, the second
  # — committed cold, parked on the lock — re-checks under the lock (D1) and
  # skips the redundant reinstall. Both exit 0 and the published binary
  # matches the expected hash; the counts prove exactly one download.
  case_concurrent_installs() {
    fresh_case concurrent-installs
    for trial in {1..5}; do
      # Each trial starts from a COLD cache (fresh per-trial SCAN_TOOLS_DIR):
      # the D1 skip under test is the SECOND install's, not the first's.
      export SCAN_TOOLS_DIR="$scratch/cache/concurrent-installs/trial-$trial"
      bin="$(scan_tools_dir fixture)/fixture-1.0-linux-amd64"
      mkdir -p "$(scan_tools_dir fixture)"
      fixture_key="binary-$trial"
      fixture_install >"$scratch/first.log" 2>&1 & first=$!
      for attempt in {1..500}; do
        if [ -f "$scratch/ready-binary-$trial" ]; then break; fi
        sleep 0.01
      done
      if [ ! -f "$scratch/ready-binary-$trial" ]; then
        wait "$first" || true
        cat "$scratch/first.log"
        fail_case concurrent-installs "trial $trial: the first install never finished its download"
      fi
      fixture_install >"$scratch/second.log" 2>&1 & second=$!
      rc1=0; wait "$first" || rc1=$?
      rc2=0; wait "$second" || rc2=$?
      if [ "$rc1" -ne 0 ] || [ "$rc2" -ne 0 ]; then
        echo "scan-tools self-test: case concurrent-installs trial $trial FAIL ($rc1, $rc2)"
        cat "$scratch/first.log" "$scratch/second.log"
        exit 1
      fi
      if [ "$(shasum -a 256 "$bin" | awk '{print $1}')" != "$(cat "$scratch/expected")" ]; then
        fail_case concurrent-installs "trial $trial: the published binary does not match the expected hash"
      fi
      if [ "$(counts_in_case "^binary binary-$trial\$")" != "1" ]; then
        fail_case concurrent-installs "trial $trial: the binary was downloaded $(counts_in_case "^binary binary-$trial\$") times — the second install re-downloaded under the lock instead of skipping (D1)"
      fi
      echo "scan-tools self-test: case concurrent-installs trial $trial PASS (one download, both installs verified and ran)"
    done
  }

  # Named case: reader-outside-lock (828b B.2). The first caller installs
  # with its binary already published (0755) and PARKS on the held manifest —
  # a deterministic point where the lock is held, the binary exists runnable
  # and the manifest does not. The second caller's ready check therefore
  # fails deterministically (no .sums yet): it commits to installing and
  # parks on the lock. On release the first caller finishes its in-hold
  # verification and its reader phase (exec, outside the hold) while the
  # second caller holds the lock through its own re-check skip; both must
  # exit 0, exactly one download must have happened (D1) and every
  # verification must have run inside a hold (D3).
  case_reader_outside_lock() {
    fresh_case reader-outside-lock
    arm_sums_hold 1
    fixture_main >"$scratch/rol-first.log" 2>&1 & first=$!
    if ! wait_marker "$scratch/manifest-held"; then
      touch "$scratch/release"
      wait "$first" || true
      cat "$scratch/rol-first.log"
      fail_case reader-outside-lock "the first install never parked on the held manifest"
    fi
    fixture_main >"$scratch/rol-second.log" 2>&1 & second=$!
    # Give the second caller time to pass its ready check — it must observe
    # the cache WITHOUT the manifest (the first caller still parks on it) —
    # before releasing the park. The check is two stat calls, milliseconds
    # after fork; if this grace were ever too short the hold-probe assertion
    # below fails loudly (an `unlocked` line), so the case cannot silently
    # degrade into testing nothing.
    sleep 0.5
    touch "$scratch/release"
    rc1=0; wait "$first" || rc1=$?
    rc2=0; wait "$second" || rc2=$?
    disarm_arms
    if [ "$rc1" -ne 0 ]; then
      cat "$scratch/rol-first.log"
      fail_case reader-outside-lock "the first caller failed ($rc1)"
    fi
    if [ "$rc2" -ne 0 ]; then
      cat "$scratch/rol-second.log"
      fail_case reader-outside-lock "the second caller failed ($rc2)"
    fi
    if [ "$(counts_in_case '^binary binary')" != "1" ] || [ "$(counts_in_case '^sums ')" != "1" ]; then
      fail_case reader-outside-lock "requests in case: binary=$(counts_in_case '^binary binary') sums=$(counts_in_case '^sums ') (want 1/1) — the second caller re-downloaded under the lock instead of skipping (D1)"
    fi
    local probe_lines=0
    [ -f "$scratch/hold-probe" ] && probe_lines=$(wc -l < "$scratch/hold-probe")
    if [ "$probe_lines" -ne 2 ]; then
      fail_case reader-outside-lock "expected exactly 2 verifications (one per caller), recorded $probe_lines — the harness did not exercise the verification paths"
    fi
    if [ "$(sort -u "$scratch/hold-probe")" != "locked" ]; then
      fail_case reader-outside-lock "verifications ran outside the install hold ($(sort -u "$scratch/hold-probe" | tr '\n' ' ')) — the per-run verify must run inside the hold (D3)"
    fi
    mode=$(stat -c %a "$bin")
    if [ "$mode" != "755" ]; then
      fail_case reader-outside-lock "the published mode is $mode, not 755 (D2)"
    fi
    echo "scan-tools self-test: case reader-outside-lock PASS (both callers ran while the lock was held; one download; verifications in-hold; published mode $mode)"
  }

  # Named case: publish-is-runnable (828b B.3). The install parks on the held
  # manifest AFTER the binary is published under its final name; a concurrent
  # reader samples the published mode every 10ms for the whole park and must
  # never see it non-executable — with mode-on-the-part-file (D2) the only
  # observable states are 755 and absent.
  case_publish_is_runnable() {
    fresh_case publish-is-runnable
    arm_sums_hold 1
    : > "$scratch/modes"
    fixture_install >"$scratch/pir-install.log" 2>&1 & first=$!
    if ! wait_marker "$scratch/manifest-held"; then
      touch "$scratch/release"
      wait "$first" || true
      cat "$scratch/pir-install.log"
      fail_case publish-is-runnable "the install never parked on the held manifest"
    fi
    for i in {1..30}; do
      if m=$(stat -c %a "$bin" 2>/dev/null); then
        echo "$m" >> "$scratch/modes"
      else
        echo absent >> "$scratch/modes"
      fi
      sleep 0.01
    done
    touch "$scratch/release"
    rc1=0; wait "$first" || rc1=$?
    disarm_arms
    if [ "$rc1" -ne 0 ]; then
      cat "$scratch/pir-install.log"
      fail_case publish-is-runnable "the install failed ($rc1)"
    fi
    if grep -qx 664 "$scratch/modes"; then
      fail_case publish-is-runnable "a reader observed the published binary non-executable mid-install (modes seen: $(sort -u "$scratch/modes" | tr '\n' ' '))"
    fi
    if [ "$(grep -cv '^absent$' "$scratch/modes")" -eq 0 ]; then
      fail_case publish-is-runnable "the reader never saw the published binary at all (modes: $(sort -u "$scratch/modes" | tr '\n' ' ')) — the case sampled nothing"
    fi
    echo "scan-tools self-test: case publish-is-runnable PASS (modes seen by the concurrent reader: $(sort -u "$scratch/modes" | tr '\n' ' '))"
  }

  # Named case: verify-under-lock (828b B.4). Same deterministic forcing as
  # reader-outside-lock: the first caller parks mid-install (binary already
  # published, manifest held), so the second caller commits cold and parks on
  # the lock. A bad-manifest substitution is ARMED for the second sums
  # request — and must NEVER fire: the second caller's re-check skip (D1)
  # means no second download happens, so a lock-holding installer's failure
  # can no longer destroy cache state the reader depends on. Assertions: both
  # callers exit 0, exactly one sums request was served (the good one), the
  # armed substitution never fired, every verification ran in-hold (D3) and
  # the published binary is intact and runnable.
  case_verify_under_lock() {
    fresh_case verify-under-lock
    arm_sums_hold 1
    arm_sums_bad 2
    fixture_main >"$scratch/vul-first.log" 2>&1 & first=$!
    if ! wait_marker "$scratch/manifest-held"; then
      touch "$scratch/release"
      wait "$first" || true
      cat "$scratch/vul-first.log"
      fail_case verify-under-lock "the first install never parked on the held manifest"
    fi
    fixture_main >"$scratch/vul-second.log" 2>&1 & second=$!
    # Release after the second caller has passed its ready check (see
    # reader-outside-lock for why this grace cannot degrade the case
    # silently).
    sleep 0.5
    touch "$scratch/release"
    rc1=0; wait "$first" || rc1=$?
    rc2=0; wait "$second" || rc2=$?
    disarm_arms
    if [ "$rc1" -ne 0 ]; then
      cat "$scratch/vul-first.log"
      fail_case verify-under-lock "the first caller failed ($rc1)"
    fi
    if [ "$rc2" -ne 0 ]; then
      cat "$scratch/vul-second.log"
      fail_case verify-under-lock "the second caller failed ($rc2)"
    fi
    if [ -f "$scratch/bad-served" ]; then
      fail_case verify-under-lock "the substituted manifest was served ($(counts_in_case '^sums ') sums requests) — the second caller re-downloaded under the lock instead of skipping (D1), and its failure then mutated cache state under the first caller"
    fi
    if [ "$(counts_in_case '^binary binary')" != "1" ] || [ "$(counts_in_case '^sums ')" != "1" ]; then
      fail_case verify-under-lock "requests in case: binary=$(counts_in_case '^binary binary') sums=$(counts_in_case '^sums ') (want 1/1) — the second caller re-downloaded (D1)"
    fi
    local probe_lines=0
    [ -f "$scratch/hold-probe" ] && probe_lines=$(wc -l < "$scratch/hold-probe")
    if [ "$probe_lines" -ne 2 ]; then
      fail_case verify-under-lock "expected exactly 2 verifications (one per caller), recorded $probe_lines — the harness did not exercise the verification paths"
    fi
    if [ "$(sort -u "$scratch/hold-probe")" != "locked" ]; then
      fail_case verify-under-lock "verifications ran outside the install hold ($(sort -u "$scratch/hold-probe" | tr '\n' ' ')) — the per-run verify must run inside the hold (D3)"
    fi
    if [ ! -x "$bin" ] || [ "$(shasum -a 256 "$bin" | awk '{print $1}')" != "$(cat "$scratch/expected")" ]; then
      fail_case verify-under-lock "the published binary is missing, non-executable or does not match the expected hash — cache state was destroyed under the readers"
    fi
    echo "scan-tools self-test: case verify-under-lock PASS (armed substitution never served; both callers verified in-hold and ran; binary intact)"
  }

  # ---- the shared rules of the 828 r4 cases --------------------------------
  # lines_of <file>: its line count, 0 when it does not exist.
  lines_of() {
    if [ -f "$1" ]; then wc -l < "$1" | tr -d ' '; else echo 0; fi
  }
  # Before a phase that reads the probe: the probe can open and take THIS lock
  # while it is free (else every later `locked` would be meaningless); then the
  # probe file starts empty.
  probe_preflight() {   # <case> <phase>
    local line
    mkdir -p "$(scan_tools_dir fixture)"
    line=$(probe_lock)
    [ "$line" = unlocked ] || tooling_fail "$1" "$2: hold probe error — on the free lock the probe printed '$line', not 'unlocked'"
    : > "$scratch/hold-probe"
  }
  # A probe-error line anywhere fails the case as tooling, never as a verdict.
  probe_errors_check() {   # <case> <phase>
    if [ -f "$scratch/hold-probe" ] && grep -q '^probe-error' "$scratch/hold-probe"; then
      tooling_fail "$1" "$2: hold probe error — $(grep '^probe-error' "$scratch/hold-probe" | head -n 1)"
    fi
  }
  # A fresh descriptor takes the lock without waiting (released again).
  lock_free_now() {
    local fd r=0
    exec {fd}>"$(scan_tools_dir fixture)/.install.lock" || return 2
    command flock -n "$fd" || r=$?
    exec {fd}>&-
    return "$r"
  }
  # The fixture installer, counted at entry (one line per entry, the caller's
  # name when one is set).
  entered_install() {
    echo "${queue_caller:-main}" >> "$markers/installs"
    fixture_install "$@"
  }
  # A queue is observed ON THE LOCK, once (call inside a case's subshell). The
  # case arms it for one caller by writing <caller>-armed; the first lock call
  # with -w that caller makes while the file exists consumes it and tries the
  # SAME descriptor with `flock -n -E 42`: 42 → <caller>-contended, then the
  # real call; 0 → it took a free lock, <caller>-uncontended; anything else →
  # <caller>-flock-error and that status. Every other call is forwarded as is.
  use_queue_flock() {
    flock() {
      local who="${queue_caller:-}" a has_w=0 fd qrc=0
      for a in "$@"; do
        case "$a" in -w) has_w=1 ;; esac
      done
      if [ "$has_w" -eq 1 ] && [ -n "$who" ] && [ -f "$markers/$who-armed" ]; then
        rm -f "${markers:?}/${who:?}-armed"
        fd="${*: -1}"
        command flock -n -E 42 "$fd" || qrc=$?
        case "$qrc" in
          42)
            : > "$markers/$who-contended"
            echo "$who contended" >> "$markers/queue.log"
            command flock "$@"
            return $?
            ;;
          0)
            : > "$markers/$who-uncontended"
            echo "$who uncontended" >> "$markers/queue.log"
            return 0
            ;;
          *)
            : > "$markers/$who-flock-error"
            echo "$who flock-error $qrc" >> "$markers/queue.log"
            return "$qrc"
            ;;
        esac
      fi
      command flock "$@"
    }
  }

  # Named case: publish-stops-at-rename (828 r4, D1). The observation is made
  # AT the rename, not by sampling: a `mv` wrapper performs the real rename
  # and, when it published the fixture binary, records its mode and the status
  # of executing it before returning to the helper. Publishing with a mode
  # must mean the binary is runnable the instant it has its final name.
  case_publish_stops_at_rename() (
    local c=publish-stops-at-rename dir control obs line drc=0 crc=0
    umask 022
    fresh_case "$c"
    dir=$(scan_tools_dir fixture)
    mkdir -p "$dir"
    # Positive control: this directory can execute a 0755 script at all.
    control="$dir/control"
    printf '#!/bin/sh\nexit 0\n' > "$control"
    chmod 0755 "$control"
    "$control" >/dev/null 2>&1 || crc=$?
    [ "$crc" -eq 0 ] || tooling_fail "$c" "the positive control (a 0755 script in the tool directory) exited $crc: this directory cannot execute anything"
    rm -f "${control:?}"
    obs="$markers/at-rename"
    : > "$obs"
    mv() {
      command mv "$@" || return $?
      if [ "${*: -1}" = "$bin" ]; then
        local m rc=0
        m=$(stat -c %a "$bin")
        "$bin" >/dev/null 2>&1 || rc=$?
        echo "$m $rc" >> "$obs"
      fi
    }
    ( scan_tools_download self-test "$url/binary" "$bin" 0755 ) > "$markers/download.log" 2>&1 || drc=$?
    unset -f mv
    if [ "$drc" -ne 0 ]; then
      cat "$markers/download.log" >&2
      tooling_fail "$c" "the download through the fixture server exited $drc"
    fi
    [ "$(lines_of "$obs")" -eq 1 ] || fail_case "$c" "the rename of the fixture binary was observed $(lines_of "$obs") times, not once"
    line=$(cat "$obs")
    [ "$line" = "755 0" ] || fail_case "$c" "at the rename the published binary was '$line' (mode, exec status), not '755 0' — it was published before its mode was set"
    echo "scan-tools self-test: case $c PASS (at the rename: mode 755, exec status 0)"
  )

  # Named case: warm-ready-holds-lock (828 r4, D2). Every ready call verifies
  # inside the per-tool hold, warm included; a miss, and nothing else, is cold;
  # a failing hook, a refused lock or an erroring predicate stops the caller
  # on every path (warm, fresh install, the installer's skip), each driven from
  # an AND-list where `set -e` is off.
  case_warm_ready_holds_lock() (
    local c=warm-ready-holds-lock rc probe holder hrc lockfile
    fresh_case "$c"
    lockfile="$(scan_tools_dir fixture)/.install.lock"
    rc=0; fixture_install > "$markers/setup.log" 2>&1 || rc=$?
    if [ "$rc" -ne 0 ]; then
      cat "$markers/setup.log" >&2
      tooling_fail "$c" "setup: the cold install exited $rc"
    fi
    fixture_ready || tooling_fail "$c" "setup: the cache is not warm after the cold install"
    phase_begin() {   # <phase>: its OWN baseline
      probe_preflight "$c" "$1"
      counts_base=$(lines_of "$scratch/counts")
      rm -f "${markers:?}/installs" "${markers:?}/execs" "${markers:?}/evals"
    }
    requests() { echo "binary=$(counts_in_case '^binary ') sums=$(counts_in_case '^sums ')"; }
    seen() { echo "probe lines $(lines_of "$scratch/hold-probe"), executions $(lines_of "$markers/execs")"; }
    hook_fails() { return 1; }
    counting_ready() {
      echo eval >> "$markers/evals"
      fixture_ready
    }
    erroring_ready() {
      echo eval >> "$markers/evals"
      return 2
    }

    # W — warm: no download, no install, the verification held the lock.
    phase_begin W
    rc=0; ( ready_call fixture_ready entered_install fixture_verify_run ) > "$markers/w.log" 2>&1 || rc=$?
    probe_errors_check "$c" W
    [ "$rc" -eq 0 ] || { cat "$markers/w.log" >&2; fail_case "$c" "W: the warm ready call exited $rc, not 0"; }
    [ "$(requests)" = "binary=0 sums=0" ] || fail_case "$c" "W: requests $(requests), want 0/0 — a warm call downloaded"
    [ "$(lines_of "$markers/installs")" -eq 0 ] || fail_case "$c" "W: the installer was entered on a warm cache"
    probe=$(cat "$scratch/hold-probe")
    [ "$probe" = locked ] || fail_case "$c" "W: the hold-probe line is '$probe', not 'locked' — the warm verification ran outside the per-tool hold"
    lock_free_now || fail_case "$c" "W: the lock was still held after the ready call returned"
    rc=0; "$bin" >/dev/null 2>&1 || rc=$?
    [ "$rc" -eq 0 ] || fail_case "$c" "W: the binary exited $rc after the ready call"

    # R — recovery: the predicate's file is gone, the ready call installs once.
    rm -f "${bin:?}.sums"
    phase_begin R
    rc=0; ( ready_call fixture_ready entered_install fixture_verify_run ) > "$markers/r.log" 2>&1 || rc=$?
    probe_errors_check "$c" R
    [ "$rc" -eq 0 ] || { cat "$markers/r.log" >&2; fail_case "$c" "R: the recovering ready call exited $rc, not 0"; }
    [ "$(requests)" = "binary=1 sums=1" ] || fail_case "$c" "R: requests $(requests), want 1/1"
    [ "$(lines_of "$markers/installs")" -eq 1 ] || fail_case "$c" "R: the installer was entered $(lines_of "$markers/installs") times, not once"
    probe=$(cat "$scratch/hold-probe")
    [ "$probe" = locked ] || fail_case "$c" "R: the hold-probe line is '$probe', not 'locked'"
    lock_free_now || fail_case "$c" "R: the lock was still held after the ready call returned"
    rc=0; "$bin" >/dev/null 2>&1 || rc=$?
    [ "$rc" -eq 0 ] || fail_case "$c" "R: the binary exited $rc after the ready call"

    # Q — the re-check is made under the lock: a holder changes the cache while
    # R queues on the lock; R's predicate must only ever see the changed cache.
    phase_begin Q
    fixture_ready || tooling_fail "$c" "Q: the cache is not warm before the phase"
    (
      use_queue_flock
      q_ready() {
        local r=0 seen=absent
        [ -f "$markers/h-changed" ] && seen=present
        fixture_ready || r=$?
        echo "h-changed=$seen ready=$r" >> "$markers/evals"
        return "$r"
      }
      (
        exec {h}>"$lockfile" || exit 91
        command flock -n "$h" || exit 92
        : > "$markers/h-holding"
        wait_marker "$markers/r-contended" || exit 93
        rm -f "${bin:?}.sums"
        : > "$markers/h-changed"
      ) > "$markers/q-holder.log" 2>&1 & holder=$!
      if ! wait_marker "$markers/h-holding"; then
        hrc=0; wait "$holder" || hrc=$?
        tooling_fail "$c" "Q: the holder never took the lock (status $hrc: $(cat "$markers/q-holder.log"))"
      fi
      : > "$markers/r-armed"
      rc=0
      ( queue_caller=r; ready_call q_ready entered_install fixture_verify_run && { echo r >> "$markers/execs"; "$bin" >/dev/null 2>&1; } ) > "$markers/q.log" 2>&1 || rc=$?
      hrc=0; wait "$holder" || hrc=$?
      [ "$hrc" -eq 0 ] || tooling_fail "$c" "Q: the holder exited $hrc (93: handshake timeout waiting for r-contended) — $(cat "$markers/q-holder.log")"
      if [ -f "$markers/queue.log" ] && grep -q ' flock-error ' "$markers/queue.log"; then
        tooling_fail "$c" "Q: the queue observation failed: $(cat "$markers/queue.log")"
      fi
      if grep -q '^h-changed=absent' "$markers/evals" 2>/dev/null; then
        fail_case "$c" "Q: a predicate evaluation ran with h-changed absent — the cached state was trusted from before the lock (evaluations: $(tr '\n' ';' < "$markers/evals"))"
      fi
      grep -q '^h-changed=present ready=1$' "$markers/evals" 2>/dev/null || fail_case "$c" "Q: no predicate evaluation saw the changed cache as cold (evaluations: $(tr '\n' ';' < "$markers/evals" 2>/dev/null))"
      [ "$(cat "$markers/queue.log" 2>/dev/null)" = "r contended" ] || fail_case "$c" "Q: no queue was observed (queue.log: $(tr '\n' ';' < "$markers/queue.log" 2>/dev/null))"
      [ "$(lines_of "$markers/installs")" -eq 1 ] || fail_case "$c" "Q: the installer was entered $(lines_of "$markers/installs") times, not once"
      [ "$(requests)" = "binary=1 sums=1" ] || fail_case "$c" "Q: requests $(requests), want 1/1"
      [ "$rc" -eq 0 ] || { cat "$markers/q.log" >&2; fail_case "$c" "Q: the ready call exited $rc, not 0"; }
      [ "$(lines_of "$markers/execs")" -eq 1 ] || fail_case "$c" "Q: the binary did not run after the ready call"
    )

    # H — a failing hook on the warm path stops the caller.
    phase_begin H
    rc=0
    ( ready_call fixture_ready entered_install hook_fails hold_probe && { echo x >> "$markers/execs"; "$bin" >/dev/null 2>&1; } ) > "$markers/h.log" 2>&1 || rc=$?
    probe_errors_check "$c" H
    [ "$rc" -eq 2 ] || fail_case "$c" "H: a warm ready call whose first hook returned 1 exited $rc, not 2 ($(seen))"
    [ "$(lines_of "$scratch/hold-probe")" -eq 0 ] || fail_case "$c" "H: the hook after the failing one ran"
    [ "$(lines_of "$markers/installs")" -eq 0 ] || fail_case "$c" "H: the installer was entered"
    [ "$(lines_of "$markers/execs")" -eq 0 ] || fail_case "$c" "H: the caller executed the tool"

    # L — a refused lock: the lib's own timeout, nothing evaluated or run.
    phase_begin L
    rc=0
    (
      flock() {
        local a
        for a in "$@"; do
          case "$a" in -w) return 1 ;; esac
        done
        command flock "$@"
      }
      ready_call counting_ready entered_install hold_probe && { echo x >> "$markers/execs"; "$bin" >/dev/null 2>&1; }
    ) > "$markers/l.log" 2>&1 || rc=$?
    probe_errors_check "$c" L
    [ "$rc" -eq 2 ] || fail_case "$c" "L: a refused lock exited $rc, not 2"
    grep -q 'no verdict — install lock timed out after 120s' "$markers/l.log" || fail_case "$c" "L: the lib's timeout message is missing ($(cat "$markers/l.log"))"
    [ "$(lines_of "$markers/evals")" -eq 0 ] || fail_case "$c" "L: the predicate was evaluated without the lock"
    [ "$(lines_of "$markers/installs")" -eq 0 ] || fail_case "$c" "L: the installer was entered"
    [ "$(lines_of "$markers/execs")" -eq 0 ] || fail_case "$c" "L: the caller executed the tool"

    # E — a predicate that errors is a tooling failure, never a miss.
    phase_begin E
    rc=0
    ( ready_call erroring_ready entered_install hold_probe && { echo x >> "$markers/execs"; "$bin" >/dev/null 2>&1; } ) > "$markers/e.log" 2>&1 || rc=$?
    probe_errors_check "$c" E
    [ "$(lines_of "$markers/installs")" -eq 0 ] || fail_case "$c" "E: the installer was entered after the predicate errored (status 2) — an error was read as a miss"
    [ "$rc" -eq 2 ] || fail_case "$c" "E: an erroring predicate exited $rc, not 2 ($(seen))"
    [ "$(lines_of "$scratch/hold-probe")" -eq 0 ] || fail_case "$c" "E: a hook ran after the predicate errored"
    [ "$(requests)" = "binary=0 sums=0" ] || fail_case "$c" "E: requests $(requests), want 0/0"
    [ "$(lines_of "$markers/execs")" -eq 0 ] || fail_case "$c" "E: the caller executed the tool"

    # C — a failing hook on the fresh-install path stops the caller.
    rm -f "${bin:?}" "${bin:?}.sums"
    phase_begin C
    rc=0
    ( ready_call fixture_ready entered_install hook_fails hold_probe && { echo x >> "$markers/execs"; "$bin" >/dev/null 2>&1; } ) > "$markers/c.log" 2>&1 || rc=$?
    probe_errors_check "$c" C
    [ "$rc" -eq 2 ] || fail_case "$c" "C: a cold ready call whose first hook returned 1 exited $rc, not 2 ($(seen))"
    [ "$(lines_of "$markers/installs")" -eq 1 ] || fail_case "$c" "C: the installer was entered $(lines_of "$markers/installs") times, not once"
    [ "$(requests)" = "binary=1 sums=1" ] || fail_case "$c" "C: requests $(requests), want 1/1"
    [ "$(lines_of "$scratch/hold-probe")" -eq 0 ] || fail_case "$c" "C: the hook after the failing one ran"
    [ "$(lines_of "$markers/execs")" -eq 0 ] || fail_case "$c" "C: the caller executed the tool"

    # S — a failing hook on the installer's skip path stops the caller (the
    # installer called directly, as a caller that queued behind another).
    phase_begin S
    fixture_ready || tooling_fail "$c" "S: the cache is not warm before the phase"
    rc=0
    ( fixture_install hook_fails hold_probe && { echo x >> "$markers/execs"; "$bin" >/dev/null 2>&1; } ) > "$markers/s.log" 2>&1 || rc=$?
    probe_errors_check "$c" S
    [ "$rc" -eq 2 ] || fail_case "$c" "S: the installer's skip path with a failing first hook exited $rc, not 2 ($(seen))"
    [ "$(requests)" = "binary=0 sums=0" ] || fail_case "$c" "S: requests $(requests), want 0/0 — the re-check under the lock did not find the cache"
    [ "$(lines_of "$scratch/hold-probe")" -eq 0 ] || fail_case "$c" "S: the hook after the failing one ran"
    [ "$(lines_of "$markers/execs")" -eq 0 ] || fail_case "$c" "S: the caller executed the tool"
    echo "scan-tools self-test: case $c PASS (W, R, Q, H, L, E, C, S: warm and cold verification held the lock; every failure stopped the caller)"
  )

  # Named case: sidecar-names-published-file (828 r4, D3). The two unchanged
  # production helpers, with an extracted name that differs from the published
  # one (gitleaks and trivy), must verify what they published. Each leg runs
  # in its own subshell and only records; the asserts read the records.
  sidecar_leg() (   # <leg> <extracted name> <published name>
    local out="$markers/leg-$1" src_name="$2" dest_name="$3" dir tmp dest prc=0 vrc=0 hash
    mkdir -p "$out"
    echo "$dest_name" > "$out/dest-name"
    dir=$(scan_tools_dir "$src_name")
    mkdir -p "$dir" || true
    [ -d "$dir" ] || { echo "no destination directory $dir" > "$out/tooling"; exit 0; }
    tmp=$(mktemp -d "$scratch/leg.XXXXXX")
    printf '#!/bin/sh\nexit 0\n' > "$tmp/$src_name"
    dest="$dir/$dest_name"
    ( scan_tools_publish_binary self-test "$tmp/$src_name" "$dest" ) > "$out/publish.log" 2>&1 || prc=$?
    [ "$prc" -eq 0 ] || { echo "the publish exited $prc: $(cat "$out/publish.log")" > "$out/tooling"; exit 0; }
    hash=$(shasum -a 256 "$dest" | awk '{print $1}') || true
    [ -n "$hash" ] || { echo "no hash of the published file $dest" > "$out/tooling"; exit 0; }
    echo "$hash" > "$out/hash"
    awk '{print $1}' "$dest.sha256" > "$out/field1" 2>/dev/null || true
    awk '{print $2}' "$dest.sha256" > "$out/field2" 2>/dev/null || true
    ( scan_tools_verify_sidecar self-test "$dest" ) > "$out/verify.log" 2>&1 || vrc=$?
    echo "$vrc" > "$out/verify-status"
  )
  sidecar_leg_assert() {   # <case> <leg>: prints the leg's first failed assertion, returns 1
    local out="$markers/leg-$2" name
    name=$(cat "$out/dest-name" 2>/dev/null || echo '?')
    if [ -f "$out/tooling" ]; then
      echo "scan-tools self-test: case $1 FAIL (tooling, not a verdict) — leg $2 ($name): $(cat "$out/tooling")" >&2
      return 1
    fi
    if [ ! -f "$out/verify-status" ]; then
      echo "scan-tools self-test: case $1 FAIL (tooling, not a verdict) — leg $2 ($name): the leg recorded no verify status" >&2
      return 1
    fi
    if [ "$(cat "$out/verify-status")" != 0 ]; then
      echo "scan-tools self-test: case $1 FAIL — leg $2 ($name): the sidecar verification exited $(cat "$out/verify-status"), not 0 — $(cat "$out/verify.log")" >&2
      return 1
    fi
    if [ "$(cat "$out/field2")" != "$name" ]; then
      echo "scan-tools self-test: case $1 FAIL — leg $2 ($name): the sidecar names '$(cat "$out/field2")', not the published file" >&2
      return 1
    fi
    if [ "$(cat "$out/field1")" != "$(cat "$out/hash")" ]; then
      echo "scan-tools self-test: case $1 FAIL — leg $2 ($name): the sidecar's hash is not the published file's" >&2
      return 1
    fi
  }
  case_sidecar_names_published_file() (
    local c=sidecar-names-published-file failed=0
    fresh_case "$c"
    ( sidecar_leg 1 gitleaks gitleaks-8.30.1-linux-x64 ) || true
    # The grammar of container-scan.sh's cached name (trivy-<v>-<os>-<uname -m>),
    # not the archive's name.
    ( sidecar_leg 2 trivy trivy-0.74.0-Linux-x86_64 ) || true
    sidecar_leg_assert "$c" 1 || failed=1
    sidecar_leg_assert "$c" 2 || failed=1
    [ "$failed" -eq 0 ] || exit 1
    echo "scan-tools self-test: case $c PASS (gitleaks and trivy: the sidecar names the published file and verifies it)"
  )

  # The private cache root (828 r4, C), asserted after the cases in both the
  # bare and the named form: with SCAN_TOOLS_DIR lost, the lookup lands under
  # this self-test's scratch, and nothing escaped there.
  cache_root_check() {
    local fallback entries
    fallback=$(unset SCAN_TOOLS_DIR; scan_tools_root)
    case "$fallback" in
      "$scratch"/*) ;;
      *)
        echo "scan-tools self-test: FAIL — the private cache root is not in force (the fallback root is $fallback)" >&2
        exit 1
        ;;
    esac
    if [ -d "$fallback" ]; then
      entries=$(find "$fallback" -mindepth 1)
      if [ -n "$entries" ]; then
        echo "scan-tools self-test: FAIL — a case wrote under the private fallback root, not its own SCAN_TOOLS_DIR: $(echo "$entries" | tr '\n' ' ')" >&2
        exit 1
      fi
    fi
    echo "scan-tools self-test: cache root PASS (the fallback root lies under the self-test's scratch and holds no entry)"
  }

  # Bare invocation (pregate) runs all four cases; named arguments run just
  # those cases — the red/green evidence runs cite one case at a time.
  if [ "$#" -gt 0 ]; then
    for name in "$@"; do
      "case_${name//-/_}"
    done
  else
    case_concurrent_installs
    case_reader_outside_lock
    case_publish_is_runnable
    case_verify_under_lock
  fi
  cache_root_check
  echo 'scan-tools self-test: 4/4 cases PASS'
)
