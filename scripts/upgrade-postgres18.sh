#!/usr/bin/env bash
# Explicit offline migration for the stock single-database deployment.
# No Compose environment, operator key or live connection is needed.
set -euo pipefail
cd "$(dirname "$0")/.."
if [[ $# != 2 || $1 != --copy-stopped-volume || ! $2 =~ ^[a-zA-Z0-9][a-zA-Z0-9_.-]+$ ]]; then
  echo 'Usage: bash scripts/upgrade-postgres18.sh --copy-stopped-volume ORIGINAL_VOLUME' >&2
  exit 2
fi
source_volume=$2
check_source() {
  docker volume inspect "$source_volume" >/dev/null
  local clients
  clients=$(docker ps -q --filter "volume=$source_volume")
  if [[ -n $clients ]]; then
    echo 'Stop all writers and the PostgreSQL 16 container before copying.' >&2
    exit 1
  fi
}
check_source
target="inboxbridge-pg18-$(openssl rand -hex 12)"
docker volume create --name "$target" --label dev.inboxbridge.upgrade=16-to-18 --label "dev.inboxbridge.source=$source_volume" >/dev/null
echo "New destination volume: $target" >&2
trap 'echo "Upgrade incomplete. Keep the original volume. Do not activate $target." >&2' ERR

# The old server runs on an anonymous copy. --rm only discards that copy.
worker() {
  local image=$1 phase=$2 destination=$3
  shift 3
  docker run --rm --network none \
    --mount "type=bind,src=$PWD/docker,dst=/opt/bridge,readonly" \
    --mount "type=volume,src=$target,dst=$destination,volume-nocopy" \
    "$@" "$image" bash /opt/bridge/postgres-upgrade.sh "$phase"
}
worker postgres:16.16 export /upgrade --mount "type=volume,src=$source_volume,dst=/original,readonly,volume-nocopy"
check_source
worker postgres:18.7 restore /var/lib/postgresql
check_source
echo "Verified copy ready. Keep the old stack stopped and follow docs/SETUP.md before cutover."
echo "INBOXBRIDGE_POSTGRES18_VOLUME=$target"
