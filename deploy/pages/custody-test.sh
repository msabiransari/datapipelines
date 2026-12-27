#!/usr/bin/env bash
# Offline host control. No deployment intent, login, network or daemon required.
set -euo pipefail
root=$(cd "$(dirname "$0")" && pwd -P)
scratch=$(mktemp -d)
trap 'rm -rf -- "$scratch"' EXIT
export DP_PAGES_CUSTODY_LOCK_FILE="$scratch/authority/enrollment.lock"
unset DP_PAGES_CUSTODY_INHERITED
umask 077
refusal='{"code":"page.unavailable"}'
run() {
    bash -eu -c 'source "$1/custody.sh"; echo admitted' probe "$root"
}
refused() {
    local status=0
    run >"$scratch/out" 2>"$scratch/err" || status=$?
    [[ $status == 1 && ! -s $scratch/out ]]
    printf '%s\n' "$refusal" | cmp - "$scratch/err"
}
(
    source "$root/custody.sh"
    inode=$(stat -c '%d:%i' "$DP_PAGES_CUSTODY_LOCK_FILE")
    [[ $(run) == admitted ]]
    (unset DP_PAGES_CUSTODY_INHERITED; exec 9>&-; refused)
    [[ $(stat -c '%d:%i' "$DP_PAGES_CUSTODY_LOCK_FILE") == "$inode" ]]
    printf '%s' "$inode" > "$scratch/identity"
)
[[ $(run) == admitted ]]
[[ $(cat "$scratch/identity") == "$(stat -c '%d:%i' "$DP_PAGES_CUSTODY_LOCK_FILE")" ]]
(DP_PAGES_CUSTODY_INHERITED=9; export DP_PAGES_CUSTODY_INHERITED; exec 9>>"$DP_PAGES_CUSTODY_LOCK_FILE"; refused)
ln -s "$DP_PAGES_CUSTODY_LOCK_FILE" "$scratch/link"
for path in '' relative "$scratch/link" "$scratch/authority" "$scratch/bad"$'\n'; do
    DP_PAGES_CUSTODY_LOCK_FILE="$path" refused
done
chmod 0755 "$scratch/authority"
refused
printf '%s\n' 'Pages custody exclusion, inheritance, retry and path refusals passed'
