#!/bin/bash
set -euo pipefail
source "$(dirname "${BASH_SOURCE[0]}")/postgres-storage.sh"

check_database() {
  local state=$1 marker=$1/$PG_MAJOR pending=$1/18.bootstrap id result
  local first_start=${2:-/run/inboxbridge-new-install}
  local psql_args=(-XAtq -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge)
  # initdb uses a socket-only temporary server. Wait for the final listener.
  PGSSLMODE=require pg_isready -q -h 127.0.0.1 -U inboxbridge -d inboxbridge
  id=$(psql "${psql_args[@]}" -c 'SELECT system_identifier FROM pg_control_system()')
  [[ $id =~ ^[0-9]+$ ]] || return 1
  if [[ $PG_MAJOR == 18 && -f $first_start && ! -e $marker && ! -L $marker &&
        ! -e $pending && ! -L $pending && ! -e $state/16 && ! -L $state/16 ]]; then
    # Only the entrypoint that saw a genuinely empty volume can grant this
    # exemption. It must survive container recreation until Flyway runs.
    (umask 077; set -C; printf '%s\n' "$id" > "$pending")
  fi
  if [[ $PG_MAJOR == 18 && ( -e $pending || -L $pending ) ]]; then
    [[ ! -e $state/16 && ! -L $state/16 && ${INBOXBRIDGE_POSTGRES18_AUTOMATIC:-} == 1 &&
       ${INBOXBRIDGE_REQUIRE_EXISTING_DATABASE:-} == auto ]] || return 1
    check_identity "$pending" "$id" || return 1
    if [[ -e $marker || -L $marker ]]; then check_identity "$marker" "$id" || return 1; fi
    result=$(psql "${psql_args[@]}" -c "SELECT to_regclass('public.app_user') IS NOT NULL
      AND to_regclass('public.flyway_schema_history') IS NOT NULL
      AND to_regclass('public.imported_message') IS NOT NULL")
    [[ $result == t || $result == f ]] || return 1
    if [[ $result == t ]]; then
      result=$(psql "${psql_args[@]}" -c "SELECT EXISTS (SELECT FROM public.app_user)
        AND EXISTS (SELECT FROM public.flyway_schema_history WHERE success)")
      [[ $result == t || $result == f ]] || return 1
      if [[ $result == t ]]; then rm -- "$pending"; fi
    fi
  elif [[ $PG_MAJOR == 18 || -f /run/inboxbridge-require-data ]]; then
    # Don't allow a bootstrap admin to mask an empty schema on upgrade.
    result=$(psql "${psql_args[@]}" -c \
      "SELECT EXISTS (SELECT FROM public.app_user)
          AND EXISTS (SELECT FROM public.flyway_schema_history WHERE success)
          AND to_regclass('public.imported_message') IS NOT NULL")
    [[ $result == t ]] || return 1
  fi
  if [[ ! -e $marker && ! -L $marker ]]; then
    # Never overwrite an earlier binding, including during explicit recovery.
    (umask 077; set -C; printf '%s\n' "$id" > "$marker")
  fi
  check_identity "$marker" "$id"
}

if [[ ${BASH_SOURCE[0]} == "$0" ]]; then
  check_database /var/lib/inboxbridge-state
fi
