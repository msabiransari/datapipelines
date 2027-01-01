#!/usr/bin/env bash
# Source in the host entry, before reading deployment intent. Keep FD 9 on the host.
# A nested entry sees the same open description. Never unlock or unlink the file.
pages_refuse() {
    printf '%s\n' '{"code":"page.unavailable"}' >&2
    exit 1
}

pages_lock_path() {
    local project=${APP_COMPOSE_PROJECT:-dp}
    [[ $project =~ ^[a-z0-9][a-z0-9_-]*$ ]] || return 1
    printf '%s/.local/state/datapipelines/pages/compose/%s/enrollment.lock' "$HOME" "$project"
}

pages_lock() {
    local path directory
    if [[ -v DP_PAGES_CUSTODY_LOCK_FILE ]]; then
        path=$DP_PAGES_CUSTODY_LOCK_FILE
    else
        path=$(pages_lock_path) || return 1
    fi
    [[ $path == /* && $path != *$'\n'* && $path != */ && $path != *//* ]] || return 1
    directory=${path%/*}
    [[ -n $directory && $(realpath -m -- "$directory") == "$directory" ]] || return 1
    if [[ ! -d $directory ]]; then
        (umask 077 && mkdir -p -- "$directory") || return 1
    fi
    [[ $(stat -c '%u:%a' -- "$directory") == "$EUID:700" ]] || return 1
    [[ ! -L $path && ( ! -e $path || -f $path ) ]] || return 1
    if [[ -v DP_PAGES_CUSTODY_INHERITED ]]; then
        [[ $DP_PAGES_CUSTODY_INHERITED == 9 && /proc/self/fd/9 -ef $path ]] || return 1
        grep -Eq '^lock:[[:space:]]+[0-9]+: FLOCK +ADVISORY +WRITE ' /proc/self/fdinfo/9 || return 1
    else
        local old_mode
        old_mode=$(umask)
        umask 077
        exec 9>>"$path" || return 1
        umask "$old_mode"
        flock -xn 9 || return 1
        export DP_PAGES_CUSTODY_INHERITED=9
    fi
    [[ /proc/self/fd/9 -ef $path && $(stat -c '%u:%a:%h' -- "$path") == "$EUID:600:1" ]] || return 1
    export DP_PAGES_CUSTODY_LOCK_FILE="$path"
}

pages_lock 2>/dev/null || pages_refuse
