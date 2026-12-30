#!/usr/bin/env bash
# For new installations only. Keep this folder together with the database.
set -euo pipefail
umask 077
cd "$(dirname "$0")"
project=inboxbridge-quickstart
keyfile=private/token.key
case "${1:-start}" in
  start|stop) ;;
  *) echo 'Usage: bash start.sh [start|stop]' >&2; exit 2 ;;
esac
[[ -f compose.yaml && -f compose.local.yaml && -f docker/postgres-entrypoint.sh ]] || {
  echo 'Extract the whole InboxBridge quick-start archive first.' >&2
  exit 1
}
endpoint=${DOCKER_HOST:-}
if [[ -z $endpoint || -n ${DOCKER_CONTEXT:-} ]]; then
  endpoint=$(docker context inspect --format '{{.Endpoints.docker.Host}}')
fi
[[ $endpoint == unix://* ]] || { echo 'Select a local Unix Docker context.' >&2; exit 1; }
volumes=$(docker volume ls -q --filter "label=com.docker.compose.project=$project")
if [[ ! -e private && ! -L private && ! -e certs && ! -L certs && -z $volumes && ${1:-start} == start ]]; then
  mkdir -m 700 private
  (set -C; openssl rand -base64 32 > "$keyfile")
fi
if [[ -L private || -L $keyfile || ! -f $keyfile || -L certs ]]; then
  echo 'Missing or unsafe installation files. Restore the original folder and token key. Do not generate a replacement.' >&2
  exit 1
fi
chmod 700 private
chmod 600 "$keyfile"
QUICK_START_KEY=$(cat "$keyfile")
[[ $QUICK_START_KEY =~ ^[A-Za-z0-9+/]{43}=$ ]] || { echo 'Invalid token key. Restore the original.' >&2; exit 1; }
export QUICK_START_KEY
export PUBLIC_BIND_ADDRESS=127.0.0.1 PUBLIC_PORT=3000 INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto
unset INBOXBRIDGE_POSTGRES18_VOLUME COMPOSE_ENV_FILES
compose() {
  docker compose --env-file /dev/null -p "$project" -f compose.yaml -f compose.local.yaml "$@"
}
compose config --quiet
if [[ ${1:-start} == stop ]]; then
  compose stop --timeout 120
  exit 0
fi
echo 'Keep private/token.key safe. Back it up with the database and certificates.'
compose up -d --no-build
echo 'Open https://localhost:3000 after startup. Change the initial admin password immediately.'
