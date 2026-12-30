#!/usr/bin/env bash
# Keep Docker access on the host. An isolated container cannot tell a stale
# postmaster.pid from a live postmaster in a different PID namespace.
set -euo pipefail

compose() { docker compose ${compose_args[@]+"${compose_args[@]}"} "$@"; }

require_offline() {
    local volume clients
    for volume in "$source_volume" "$target_volume"; do
        clients=$(docker ps -q --filter "volume=$volume")
        if [[ -n $clients ]]; then
            echo "Another container is using PostgreSQL volume $volume. Stop all writers before retrying." >&2
            exit 1
        fi
    done
}

prepare_upgrade() {
    local id source_volume target_volume image driver action
    # Explicit external PostgreSQL 18 and PostgreSQL 16 overrides have no workers.
    grep -qx postgres-export <<<"$services" || return 0
    compose create --no-build postgres-export
    id=$(compose ps -aq postgres-export)
    [[ $id =~ ^[0-9a-f]+$ ]] || exit 1
    source_volume=$(docker inspect -f '{{range .Mounts}}{{if and (eq .Destination "/original") (eq .Type "volume") (not .RW)}}{{.Name}}{{end}}{{end}}' "$id")
    target_volume=$(docker inspect -f '{{range .Mounts}}{{if and (eq .Destination "/upgrade") (eq .Type "volume") .RW}}{{.Name}}{{end}}{{end}}' "$id")
    [[ -n $source_volume && -n $target_volume && $source_volume != "$target_volume" ]] || {
        echo 'Expected distinct named volumes and a read-only PostgreSQL 16 source.' >&2
        exit 1
    }
    image=$(docker inspect -f '{{.Image}}' "$id")
    require_offline
    # Leave fresh installations, verified upgrades and partial targets to the
    # usual storage guards. Probe using the exact image and mounts selected above.
    action=$(docker run --rm --network none --read-only --entrypoint bash \
        --mount "type=volume,source=$source_volume,target=/original,readonly,volume-nocopy" \
        --mount "type=volume,source=$target_volume,target=/upgrade,readonly,volume-nocopy" \
        "$image" -euo pipefail -c '
            if [[ -z $(ls -A /upgrade) ]]; then
                for dir in /original /original/pgdata; do
                    if [[ -f $dir/PG_VERSION && -f $dir/postmaster.pid ]]; then echo interrupted; break; fi
                done
            fi')
    [[ $action == interrupted ]] || return 0
    driver=$(docker volume inspect -f '{{.Driver}}:{{if .Options}}custom{{else}}default{{end}}' "$source_volume")
    [[ $driver == local:default ]] || { echo 'Recovery requires a standard local Docker volume.' >&2; exit 1; }
    echo 'Checking interrupted PostgreSQL 16 on an isolated copy.'
    require_offline
    compose run --rm -T --no-deps postgres-export --offline-copy
    require_offline
    compose run --rm -T --no-deps postgres-restore
    require_offline
}

# Standard upgrades run in the current deployment directory, retaining COMPOSE_FILE.
# The development wrapper explicitly supplies its own isolated project.
compose_args=()
up_args=()
case "${1:-}" in
    --dev)
        compose_args=(--env-file /dev/null -p "${DEV_PROJECT:?Use scripts/dev}" -f dev/compose.yaml)
        up_args=(--force-recreate) ;;
    --no-build) up_args=(--no-build) ;;
    '') ;;
    *) echo 'Usage: bash scripts/upgrade.sh [--no-build]' >&2; exit 2 ;;
esac
[[ $# -le 1 ]] || exit 2
# Compose searches parent directories. Reject an unrelated project before down.
services=$(compose config --services)
if ! grep -qx postgres <<<"$services" || ! grep -qx cert-init <<<"$services"; then
    echo 'Run the upgrade in the existing InboxBridge deployment directory.' >&2
    exit 1
fi
compose down --timeout 120
prepare_upgrade
compose up -d ${up_args[@]+"${up_args[@]}"}
