#!/usr/bin/env bash
# Internal worker. Both phases run without a network or access to the live server.
set -euo pipefail
umask 077
source /opt/bridge/postgres-storage.sh
root=/var/lib/postgresql
work=$root/.bridge-migration
export PGHOST=/tmp PGUSER=inboxbridge PGDATABASE=inboxbridge LC_ALL=C
unset PGPASSWORD

start_copy() {
  gosu postgres pg_ctl -D "$PGDATA" -w -o "-c listen_addresses='' -c ssl=off -c unix_socket_directories=/tmp" \
    -l "$work/server.log" start
}
stop_copy() {
  gosu postgres pg_ctl -D "$PGDATA" -m fast -w stop
}
sql() {
  gosu postgres psql -X -qAt -v ON_ERROR_STOP=1 "$@"
}
manifest() {
  # A private deployment checkout may be readable only by the container's
  # root user. Pass the file on stdin so psql itself still runs as postgres.
  sql < /opt/bridge/postgres-manifest.sql | sha256sum
}

phase=$1
state=/var/lib/inboxbridge-state
if [[ $phase == prepare ]]; then
  [[ $PG_MAJOR == 16 && -d $state ]] || exit 1
  action=$(transition_action /original /upgrade "$state" /etc/inboxbridge/certs \
    "${INBOXBRIDGE_REQUIRE_EXISTING_DATABASE:-1}")
  case "$action" in
    fresh|reuse) exit 0 ;;
    migrate) phase=export ;;
    *) exit 1 ;;
  esac
elif [[ $phase == finish ]]; then
  [[ $PG_MAJOR == 18 ]] || exit 1
  # A failed export stops the Compose dependency chain. Existing and new
  # installations have no pending dump and go through the runtime checks.
  if [[ ! -e $work ]]; then exit 0; fi
  phase=restore
fi

case "$phase" in
  export)
    [[ $PG_MAJOR == 16 && $PGDATA == "$root/data" ]] || exit 1
    # The source and destination are separate from the disposable server copy.
    work=/upgrade/.bridge-migration
    contents=$(ls -A /upgrade)
    [[ -z $contents && -z $(ls -A "$PGDATA") ]] || exit 1
    old=$(resolve_pg16 /original /original 1)
    source_id=$(cluster_id "$old")
    [[ $source_id =~ ^[0-9]+$ ]] || exit 1
    mode=$(pg16_copy_mode "$old" "${2:-}")
    if [[ $mode == recover ]]; then
      [[ $1 == prepare && $PGDATA == /var/lib/postgresql/data ]]
      # A one-off compose run --rm owns this anonymous PGDATA. The source
      # stays read-only and no target markers exist if WAL recovery fails.
      snapshot=$(pg16_digest "$old")
      cp -a "$old/." "$PGDATA/"
      [[ $(pg16_digest "$PGDATA") == "$snapshot" && $(pg16_digest "$old") == "$snapshot" ]] ||
        storage_error 'Source changed during recovery copy'
      chown postgres:postgres "$PGDATA"
      chmod 700 "$PGDATA"
      rm -- "$PGDATA/postmaster.pid"
      gosu postgres pg_ctl -D "$PGDATA" -t 600 -w -o "-c listen_addresses='' -c ssl=off -c unix_socket_directories=/tmp" \
        -l /tmp/pg16-recovery.log start || storage_error 'PostgreSQL 16 WAL recovery failed on the private copy'
      [[ $(sql -c 'SELECT NOT pg_is_in_recovery()') == t ]] || storage_error 'Recovery did not reach a primary'
      stop_copy
      [[ $(pg16_copy_mode "$PGDATA" '') == clean && $(cluster_id "$PGDATA") == "$source_id" ]] ||
        storage_error 'Recovered copy failed verification'
      [[ $(pg16_digest "$old") == "$snapshot" ]] || storage_error 'Source changed during recovery'
      echo 'PostgreSQL 16 recovered and stopped cleanly on a private copy.'
    fi
    if [[ $1 == prepare ]]; then
      if [[ ! -e $state/16 ]]; then
        (set -C; printf '%s\n' "$source_id" > "$state/16")
      fi
      check_identity "$state/16" "$source_id"
      # Compose down can leave anonymous volumes behind. Keep the temporary
      # physical copy inside the new, private work directory instead.
      if [[ $mode == clean ]]; then PGDATA=$work/cluster; fi
    fi
    (set -C; printf '%s\n' "$source_id" > /upgrade/.inboxbridge-source)
    sha256sum < "$old/global/pg_control" > /upgrade/.inboxbridge-control
    mkdir -m 700 "$work"
    chown postgres:postgres "$work"
    if [[ $mode == clean ]]; then
      if [[ $1 == prepare ]]; then mkdir -m 700 "$PGDATA"; fi
      cp -a "$old/." "$PGDATA/"
      chown postgres:postgres "$PGDATA"
      chmod 700 "$PGDATA"
    fi
    start_copy
    # Reject custom installations whose roles, permissions or data would be
    # incomplete after restoring only the stock InboxBridge database.
    valid=$(sql -c "SELECT current_setting('server_version_num')::int / 10000 = 16
      AND current_setting('server_encoding') = 'UTF8'
      AND NOT EXISTS (SELECT FROM pg_roles WHERE rolname !~ '^pg_' AND rolname <> 'inboxbridge')
      AND NOT EXISTS (SELECT FROM pg_database WHERE datname NOT IN ('template0','template1','postgres','inboxbridge'))
      AND NOT EXISTS (SELECT FROM pg_tablespace WHERE spcname NOT IN ('pg_default','pg_global'))
      AND NOT EXISTS (SELECT FROM pg_namespace WHERE nspname !~ '^pg_' AND nspname NOT IN ('public','information_schema'))
      AND EXISTS (SELECT FROM pg_database WHERE datname = 'inboxbridge' AND datlocprovider = 'c' AND datcollate = datctype)
      AND EXISTS (SELECT FROM pg_authid WHERE rolname = 'inboxbridge' AND rolpassword LIKE 'SCRAM-SHA-256%')
      AND EXISTS (SELECT FROM public.flyway_schema_history WHERE success)
      AND EXISTS (SELECT FROM public.app_user)
      AND to_regclass('public.imported_message') IS NOT NULL")
    [[ $valid == t ]] || storage_error 'Expected a standard populated InboxBridge installation'
    [[ $(sql -d postgres -c "SELECT count(*) FROM pg_class WHERE relnamespace='public'::regnamespace") == 0 ]] ||
      storage_error 'The maintenance database contains additional objects'
    sql -c "SELECT datcollate FROM pg_database WHERE datname=current_database()" > "$work/locale"
    sql -c "SELECT format('ALTER ROLE inboxbridge PASSWORD %L;', rolpassword) FROM pg_authid WHERE rolname='inboxbridge'" > "$work/role.sql"
    manifest > "$work/expected"
    gosu postgres pg_dump --format=custom --file="$work/data.dump" inboxbridge
    stop_copy
    [[ $(sha256sum < "$old/global/pg_control") == "$(cat /upgrade/.inboxbridge-control)" ]] ||
      storage_error 'Source changed during export'
    if [[ $mode == recover ]]; then
      [[ $(pg16_digest "$old") == "$snapshot" ]] || storage_error 'Source changed during export'
    elif [[ $1 == prepare ]]; then
      rm -rf -- /upgrade/.bridge-migration/cluster
    fi
    ;;
  restore)
    [[ $PG_MAJOR == 18 && $PGDATA == "$root/18/docker" && ! -e $root/18 && ! -e $root/.inboxbridge-verified ]] || exit 1
    [[ -s $work/data.dump && -s $work/expected && -s $work/role.sql && -s $work/locale ]] || exit 1
    install -d -o postgres -g postgres -m 700 "$root/18" "$PGDATA"
    gosu postgres initdb -D "$PGDATA" --username=inboxbridge --locale="$(cat "$work/locale")" \
      --encoding=UTF8 --auth-local=trust --auth-host=scram-sha-256 >/dev/null
    start_copy
    gosu postgres createdb inboxbridge
    sql < "$work/role.sql"
    gosu postgres pg_restore --exit-on-error --single-transaction --dbname=inboxbridge "$work/data.dump"
    manifest > "$work/actual"
    [[ $(cat "$work/actual") == "$(cat "$work/expected")" ]] || storage_error 'Restored data verification failed'
    stop_copy
    printf "\nlisten_addresses = '*'\n" >> "$PGDATA/postgresql.conf"
    printf '\nhostssl all all all scram-sha-256\n' >> "$PGDATA/pg_hba.conf"
    id=$(cluster_id "$PGDATA")
    [[ $id =~ ^[0-9]+$ ]] || exit 1
    # Manual copies remain detached until explicitly selected for cutover.
    if [[ $1 == finish ]]; then bind_restored_pg18 "$root" "$state" "$id"; fi
    # Delete only the transient files created on the new volume, never the source.
    rm -- "$work"/{data.dump,role.sql,server.log,expected,actual,locale}
    rmdir "$work"
    printf '%s\n' "$id" > "$root/.inboxbridge-verified"
    ;;
  *) exit 2 ;;
esac
