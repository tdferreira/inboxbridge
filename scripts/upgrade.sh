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
    local id source_volume target_volume state_mount image driver action profiles
    # Rollback and external cutover overrides remove the migration profile.
    profiles=$(compose config --profiles)
    grep -qx migration <<<"$profiles" || return 0
    # Resolve Compose's actual volume names without creating either worker
    # or pulling PostgreSQL 16. Never infer names from the project directory.
    compose create --no-build postgres
    id=$(compose ps -aq postgres)
    [[ $id =~ ^[0-9a-f]+$ ]] || exit 1
    source_volume=$(docker inspect -f '{{range .Mounts}}{{if and (eq .Destination "/root/inboxbridge-pg16") (eq .Type "volume") (not .RW)}}{{.Name}}{{end}}{{end}}' "$id")
    target_volume=$(docker inspect -f '{{range .Mounts}}{{if and (eq .Destination "/var/lib/postgresql") (eq .Type "volume") .RW}}{{.Name}}{{end}}{{end}}' "$id")
    state_mount=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/inboxbridge-state"}}{{if eq .Type "volume"}}{{.Name}}{{else if eq .Type "bind"}}{{.Source}}{{end}}{{end}}{{end}}' "$id")
    [[ -n $source_volume && -n $target_volume && -n $state_mount && $source_volume != "$target_volume" ]] || {
        echo 'Expected distinct database volumes, persistent identity state and a read-only PostgreSQL 16 source.' >&2
        exit 1
    }
    image=$(docker inspect -f '{{.Image}}' "$id")
    require_offline
    # A missing active target is never a new migration. The runtime guards
    # independently reject invalid or partial state even on a direct start.
    action=$(docker run --rm --network none --read-only --entrypoint bash \
        --mount "type=volume,source=$source_volume,target=/original,readonly,volume-nocopy" \
        --mount "type=volume,source=$target_volume,target=/upgrade,readonly,volume-nocopy" \
        -v "$state_mount:/state:ro" "$image" -euo pipefail -c '
            contents=$(ls -A /upgrade)
            if [[ -z $contents && ! -e /state/18 && ! -L /state/18 ]]; then
                for dir in /original /original/pgdata; do
                    if [[ -f $dir/PG_VERSION && $(cat "$dir/PG_VERSION") == 16 ]]; then
                        echo migrate
                        break
                    fi
                done
            fi')
    [[ $action == migrate ]] || return 0
    driver=$(docker volume inspect -f '{{.Driver}}:{{if .Options}}custom{{else}}default{{end}}' "$source_volume")
    [[ $driver == local:default ]] || { echo 'Recovery requires a standard local Docker volume.' >&2; exit 1; }
    echo 'Migrating PostgreSQL 16 on an isolated copy.'
    # The dev certificate subdirectory must exist before mounting it.
    compose run --rm -T --no-deps cert-init
    require_offline
    compose --profile migration run --rm -T --no-deps postgres-export --offline-copy
    require_offline
    compose --profile migration run --rm -T --no-deps postgres-restore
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
if grep -qx postgres-export <<<"$services"; then
    echo 'Do not enable the migration profile manually. Clear COMPOSE_PROFILES and retry.' >&2
    exit 1
fi
compose down --timeout 120
prepare_upgrade
compose up -d ${up_args[@]+"${up_args[@]}"}
