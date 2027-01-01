#!/usr/bin/env bash
set -euo pipefail
CUSTODY_SH="$1"
SECRETS_DIR="$2"
shift 2
# The private /run also hides the container engine. Only a test whose native clients are containers asks for its socket.
ENGINE=()
if [ -n "${DP_MATRIX_ENGINE_SOCKET:-}" ]; then
  ENGINE=(--ro-bind "$DP_MATRIX_ENGINE_SOCKET" "$DP_MATRIX_ENGINE_SOCKET")
fi
exec bwrap \
  --die-with-parent \
  --bind / / \
  --dev /dev \
  --proc /proc \
  --tmpfs /run \
  "${ENGINE[@]}" \
  --dir /run/secrets \
  --ro-bind "$SECRETS_DIR" /run/secrets/dp-pages \
  bash -c 'set -euo pipefail; source "$1"; shift; exec "$PAGES_STORE_HOME/bin/dp-pages-store" "$@"' \
  _ "$CUSTODY_SH" "$@"
