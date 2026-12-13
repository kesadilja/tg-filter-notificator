#!/usr/bin/env bash
# Exercise release selection/rollback without Docker or secrets.
set -euo pipefail
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
root="$work/production"
mkdir -p "$root/releases" "$work/bin"
install -m 600 /dev/null "$root/.env"
printf 'DATABASE_PASSWORD=placeholder\n' > "$root/.env"
export MOCK_DOCKER_LOG="$work/docker.log"
cat > "$work/bin/docker" <<'MOCK'
#!/usr/bin/env bash
set -euo pipefail
printf '%s\n' "$*" >> "$MOCK_DOCKER_LOG"
# Simulate an unhealthy candidate (but allow rollback to a healthy release).
if [[ " $* " == *" up "* && " $* " == *"/broken/compose.yaml "* ]]; then exit 1; fi
MOCK
chmod +x "$work/bin/docker"
export PATH="$work/bin:$PATH"
for name in one two broken; do
    release="$root/releases/$name"
    mkdir "$release"
    cp "$(dirname "$0")/deploy.sh" "$release/deploy.sh"
    printf 'services: {}\n' > "$release/compose.yaml"
    printf 'APP_IMAGE=ghcr.io/kesadilja/tg-filter-notificator@sha256:%064d\n' 1 > "$release/image.env"
done
run() { bash "$root/releases/$1/deploy.sh" "${@:2}"; }
# Initial failures remain available for operator login; no current release is set.
if run broken deploy "$root/releases/broken"; then exit 1; fi
[[ ! -L "$root/current" ]]
run one deploy "$root/releases/one"
[[ $(realpath "$root/current") == "$root/releases/one" ]]
run two deploy "$root/releases/two"
[[ $(realpath "$root/current") == "$root/releases/two" ]]
[[ $(realpath "$root/previous") == "$root/releases/one" ]]
if run broken deploy "$root/releases/broken"; then exit 1; fi
[[ $(realpath "$root/current") == "$root/releases/two" ]]
[[ $(realpath "$root/previous") == "$root/releases/one" ]]
[[ $(tail -1 "$MOCK_DOCKER_LOG") == *"/two/compose.yaml up "* ]]
run two rollback
[[ $(realpath "$root/current") == "$root/releases/one" ]]
[[ $(realpath "$root/previous") == "$root/releases/two" ]]
if grep -Eq '(^| )down( |$)|--volumes' "$MOCK_DOCKER_LOG"; then exit 1; fi
printf 'Deployment script tests passed.\n'
