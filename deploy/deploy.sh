#!/usr/bin/env bash
# Run only on the Lightsail instance, from a staged release directory.
set -euo pipefail
umask 077
ROOT=$(cd "$(dirname "$(realpath "$0")")/../.." && pwd)
PROJECT=tg-filter-notificator

fail() { printf '%s\n' "$*" >&2; exit 1; }
[[ -s "$ROOT/.env" ]] || fail 'Missing server .env; complete the bootstrap first.'
[[ "$(stat -c '%a' "$ROOT/.env")" == 600 ]] || fail 'Server .env must have mode 600.'
exec 9>"$ROOT/.deploy.lock"
flock -x 9

validate_release() {
    local release=$1
    [[ "$release" == "$ROOT/releases/"* && -d "$release" && -f "$release/compose.yaml" && -f "$release/image.env" ]] || return 1
    grep -Eq '^APP_IMAGE=ghcr\.io/kesadilja/tg-filter-notificator@sha256:[0-9a-f]{64}$' "$release/image.env"
}
compose() {
    local release=$1; shift
    docker compose --project-name "$PROJECT" --project-directory "$ROOT" \
        --env-file "$ROOT/.env" --env-file "$release/image.env" \
        -f "$release/compose.yaml" "$@"
}
activate() {
    local release=$1
    validate_release "$release" &&
        compose "$release" config --quiet &&
        compose "$release" pull --policy missing &&
        compose "$release" up -d --no-build --pull never --remove-orphans --wait --wait-timeout 360
}
link_release() {
    local name=$1 release=$2
    local tmp="$ROOT/.$name.$$"
    ln -s "$release" "$tmp"
    mv -Tf "$tmp" "$ROOT/$name"
}
read_release() {
    local link=$1
    if [[ -L "$ROOT/$link" ]]; then realpath "$ROOT/$link"; fi
}

current=$(read_release current)
previous=$(read_release previous)
case "${1:-}" in
    deploy)
        [[ $# -eq 2 ]] || fail 'Usage: deploy.sh deploy RELEASE_DIR'
        candidate=$(realpath "$2")
        validate_release "$candidate" || fail 'Invalid candidate release.'
        # Validate and download before touching the running version.
        compose "$candidate" config --quiet
        compose "$candidate" pull --policy missing
        if compose "$candidate" up -d --no-build --pull never --remove-orphans --wait --wait-timeout 360; then
            if [[ -n "$current" && "$current" != "$candidate" ]]; then link_release previous "$current"; fi
            link_release current "$candidate"
            printf 'Deployed and healthy: %s\n' "$(basename "$candidate")"
        else
            printf 'Deploy failed; returning to the previous known healthy release.\n' >&2
            if [[ -n "$current" ]]; then
                if activate "$current"; then
                    printf 'Previous release restored.\n' >&2
                else
                    printf 'Rollback also failed; inspect the server manually.\n' >&2
                fi
            else
                # The first launch may be waiting for Telegram's interactive login.
                # Keep it running; allow an operator to attach and rerun the workflow.
                printf 'No previous release. Candidate left on the server for initial login or diagnosis.\n' >&2
            fi
            exit 1
        fi
        ;;
    rollback)
        [[ -n "$current" && -n "$previous" ]] || fail 'No previous successful release.'
        if activate "$previous"; then
            link_release current "$previous"
            link_release previous "$current"
            printf 'Rolled back to %s\n' "$(basename "$previous")"
        else
            printf 'Rollback failed; attempting to restore the current release.\n' >&2
            activate "$current" || true
            exit 1
        fi
        ;;
    *) fail 'Usage: deploy.sh deploy RELEASE_DIR | rollback' ;;
esac
