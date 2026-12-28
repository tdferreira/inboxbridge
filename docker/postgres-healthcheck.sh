#!/bin/bash
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/postgres-storage.sh"

check_database() {
  local state=$1 marker=$1/$PG_MAJOR id result
  local psql_args=(-XAtq -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge)
  # initdb uses a socket-only temporary server. Wait for the final listener.
  PGSSLMODE=require pg_isready -q -h 127.0.0.1 -U inboxbridge -d inboxbridge
  if [[ ( $PG_MAJOR == 18 && ! -f /run/inboxbridge-new-install ) || -f /run/inboxbridge-require-data ]]; then
    # Don't allow a bootstrap admin to mask an empty schema on upgrade.
    result=$(psql "${psql_args[@]}" -c \
      "SELECT EXISTS (SELECT FROM public.app_user)
          AND EXISTS (SELECT FROM public.flyway_schema_history WHERE success)
          AND to_regclass('public.imported_message') IS NOT NULL")
    [[ $result == t ]] || return 1
  fi
  id=$(psql "${psql_args[@]}" -c 'SELECT system_identifier FROM pg_control_system()')
  [[ $id =~ ^[0-9]+$ ]] || return 1
  if [[ ! -e $marker && ! -L $marker ]]; then
    # Never overwrite an earlier binding, including during explicit recovery.
    (umask 077; set -C; printf '%s\n' "$id" > "$marker")
  fi
  check_identity "$marker" "$id"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  check_database /var/lib/inboxbridge-state
fi
