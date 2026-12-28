#!/usr/bin/env bash
set -euo pipefail
CUSTODY_SH="$1"
SECRETS_DIR="$2"
shift 2
exec bwrap \
  --die-with-parent \
  --bind / / \
  --dev /dev \
  --proc /proc \
  --tmpfs /run \
  --dir /run/secrets \
  --ro-bind "$SECRETS_DIR" /run/secrets/dp-pages \
  bash -c 'set -euo pipefail; source "$1"; shift; exec "$PAGES_STORE_HOME/bin/dp-pages-store" "$@"' \
  _ "$CUSTODY_SH" "$@"
