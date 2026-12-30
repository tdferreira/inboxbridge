# Shared by the runtime and the offline upgrade. Inspect before writing anything.
storage_error() {
  printf 'InboxBridge PostgreSQL: %s. Refusing to initialize or replace data.\n' "$*" >&2
  return 1
}

check_cluster() {
  local data=$1 expected=$2
  if [[ -L $data || -L $data/PG_VERSION || ! -f $data/PG_VERSION ||
        ! -s $data/global/pg_control || ! -d $data/base || ! -d $data/pg_wal ]]; then
    storage_error "Incomplete or unsupported cluster at $data"
    return 1
  fi
  if [[ $(cat "$data/PG_VERSION") != "$expected" ]]; then
    storage_error "Expected PostgreSQL $expected at $data, found a different major"
    return 1
  fi
}

# Some existing installs use the volume root, others have a pgdata child.
# An unrecognized layout must never fall through to the image's initdb.
resolve_pg16() {
  local root=$1 preferred=$2 require_existing=$3
  if [[ ! -d $root || -L $root || ( $preferred != "$root" && $preferred != "$root/pgdata" ) ]]; then
    storage_error "Unsupported PostgreSQL 16 mount or PGDATA"
    return 1
  fi
  if [[ -e $root/PG_VERSION && -e $root/pgdata/PG_VERSION ]]; then
    storage_error "Multiple database clusters in $root"
    return 1
  fi
  local data contents
  contents=$(ls -A "$root") || return 1
  if [[ -e $root/PG_VERSION ]]; then
    data=$root
  elif [[ -e $root/pgdata/PG_VERSION ]]; then
    data=$root/pgdata
  elif [[ $require_existing == 0 && -z $contents ]]; then
    data=$preferred
    # Fresh initialization is the only case without an existing control file.
    printf '%s\n' "$data"
    return
  else
    storage_error "Missing PG_VERSION in $root. Check the original Compose project and volume"
    return 1
  fi
  check_cluster "$data" 16 || return 1
  printf '%s\n' "$data"
}

cluster_id() {
  LC_ALL=C pg_controldata "$1" | awk -F ': *' '/^Database system identifier:/ {print $2}'
}

select_pg16() {
  local root=$1 preferred=$2 state=$3 certs=$4 mode=$5 data
  case "$mode" in
    auto)
      mode=0
      if [[ -e $certs/.require-existing-database ]]; then
        mode=1
      fi
      ;;
    0|1) ;;
    *) storage_error 'Invalid INBOXBRIDGE_REQUIRE_EXISTING_DATABASE setting'; return 1 ;;
  esac
  data=$(resolve_pg16 "$root" "$preferred" "$mode") || return 1
  if [[ ! -e $data/PG_VERSION && ( -e $state/16 || -L $state/16 ) ]]; then
    storage_error 'The recorded PostgreSQL 16 cluster is missing'
    return 1
  fi
  check_selection "$state" 16 "$data" || return 1
  printf '%s\n' "$data"
}

# Store the identity separately from PGDATA so a valid but unrelated volume
# cannot replace an installation after its first successful startup.
check_identity() {
  local marker=$1 id=$2
  if [[ ! $id =~ ^[0-9]+$ || -L $marker || ! -f $marker || $(cat "$marker") != "$id" ]]; then
    storage_error "Database identity mismatch at $marker. Check the original volume"
    return 1
  fi
}

check_selection() {
  local state=$1 major=$2 data=$3 id
  if [[ ! -d $state || -L $state ]]; then
    storage_error "Missing database state directory"
    return 1
  fi
  if [[ $major == 16 && ( -e $state/18 || -L $state/18 ) ]]; then
    storage_error "PostgreSQL 18 was activated. Check the Compose override before returning to 16"
    return 1
  fi
  if [[ $major == 18 ]]; then
    # Require the verified copy to originate from this installation.
    id=$(cat "$data/../../.inboxbridge-source") || {
      storage_error 'Missing migration source identifier'
      return 1
    }
    check_identity "$state/16" "$id" || return 1
  fi
  if [[ -e $state/$major || -L $state/$major ]]; then
    id=$(cluster_id "$data") || {
      storage_error 'Cannot read the PostgreSQL cluster identifier'
      return 1
    }
    check_identity "$state/$major" "$id" || return 1
  fi
}

check_upgraded_pg18() {
  local root=$1 data=$1/18/docker id
  check_cluster "$data" 18 || return 1
  id=$(cluster_id "$data") || return 1
  if [[ ! $id =~ ^[0-9]+$ || ! -f $root/.inboxbridge-verified ||
        $(cat "$root/.inboxbridge-verified") != "$id" ]]; then
    storage_error "Missing or mismatched PostgreSQL 18 restore verification"
    return 1
  fi
}

# Bind the verified automatic restore outside the volume before making it
# available to the server. An existing 16 marker alone can predate migration.
bind_restored_pg18() {
  local root=$1 state=$2 id=$3
  if [[ ! -d $state || -L $state || -e $state/18 || -L $state/18 || ! $id =~ ^[0-9]+$ ]]; then
    storage_error 'Missing database state or conflicting PostgreSQL 18 identity'
    return 1
  fi
  check_identity "$state/16" "$(cat "$root/.inboxbridge-source")" || return 1
  (umask 077; set -C; printf '%s\n' "$id" > "$state/18") || return 1
  check_identity "$state/18" "$id"
}

# The 16 worker uses native 16 tools. The 18 entrypoint never runs
# pg_controldata on a different major. PostgreSQL 16 ControlFileData starts
# with the native uint64 system_identifier (src/include/catalog/pg_control.h).
# On reuse, the complete control file must also match its export digest.
pg16_source_id() {
  if [[ ${PG_MAJOR:-16} == 16 ]]; then
    cluster_id "$1"
  else
    LC_ALL=C od -An -N8 -tu8 "$1/global/pg_control" | tr -d '[:space:]'
  fi
}

transition_action() {
  local original=$1 target=$2 state=$3 certs=$4 mode=$5 old source_id control
  local original_files target_files
  original_files=$(ls -A "$original") || return 1
  target_files=$(ls -A "$target") || return 1
  if [[ -z $original_files && ! -e $state/16 && ! -L $state/16 ]]; then
    if [[ -f $state/18 && -f $target/18/docker/PG_VERSION && ! -e $target/.inboxbridge-source ]]; then
      echo reuse
      return
    fi
    if [[ -z $target_files && ! -e $state/18 && ! -L $state/18 && $mode == auto &&
          ! -e $certs/.require-existing-database ]]; then
      echo fresh
      return
    fi
    storage_error 'Missing original database or previously activated PostgreSQL 18 volume'
    return 1
  fi
  old=$(resolve_pg16 "$original" "$original" 1) || return 1
  source_id=$(pg16_source_id "$old") || return 1
  [[ $source_id =~ ^[0-9]+$ ]] || return 1
  if [[ -e $state/16 || -L $state/16 ]]; then
    check_identity "$state/16" "$source_id" || return 1
  fi
  if [[ -z $target_files && ! -e $state/18 && ! -L $state/18 ]]; then
    echo migrate
    return
  fi
  # Losing an active target must never cause a replay of an old backup.
  # Also reject a source that was started again after the original copy.
  control=$(sha256sum < "$old/global/pg_control") || return 1
  if [[ ! -f $state/16 || ! -f $state/18 || ! -f $target/.inboxbridge-verified ||
        ! -f $target/.inboxbridge-control || -e $target/.bridge-migration ||
        $(cat "$target/.inboxbridge-control") != "$control" ]]; then
    storage_error 'Partial transfer, missing target or changed PostgreSQL 16 source'
    return 1
  fi
  check_identity "$target/.inboxbridge-source" "$source_id" || return 1
  echo reuse
}

# Check lineage even on direct Compose starts. A pending transfer must
# never be treated as permission to initialize a new empty database.
check_runtime_transition() {
  local action
  action=$(transition_action "$@") || return 1
  case "$action" in
    fresh|reuse) ;;
    migrate) storage_error 'PostgreSQL 16 needs migration. Run bash scripts/upgrade.sh from the existing deployment directory'; return 1 ;;
    *) storage_error 'Unexpected database transition'; return 1 ;;
  esac
}

check_automatic_pg18() {
  local root=$1 state=$2 certs=$3 mode=$4 contents id
  if [[ -e $state/16 || -L $state/16 || -e $root/.inboxbridge-source ]]; then
    check_upgraded_pg18 "$root" || return 1
    check_selection "$state" 18 "$root/18/docker" || return 1
    return
  fi
  # A genuinely new 18 installation has no 16 lineage. Once bound, even
  # its first-install settings cannot authorize replacement storage.
  if [[ -e $state/18 || -L $state/18 ]]; then
    check_cluster "$root/18/docker" 18 || return 1
    id=$(cluster_id "$root/18/docker") || return 1
    check_identity "$state/18" "$id" || return 1
    return
  fi
  contents=$(ls -A "$root") || return 1
  if [[ ! -d $state || -n $contents || $mode != auto || -e $certs/.require-existing-database ]]; then
    storage_error 'Unverified PostgreSQL 18 storage or missing installation identity'
    return 1
  fi
}

# Only the host-side upgrade command can check for mounts in other containers.
# Restrict crash recovery to the stock primary layout in a private copy.
pg16_copy_mode() {
  local data=$1 offline=$2 state path
  state=$(LC_ALL=C pg_controldata "$data" | awk -F ': *' '/^Database cluster state:/ {print $2}') || return 1
  if [[ $state == 'shut down' && ! -e $data/postmaster.pid && ! -L $data/postmaster.pid ]]; then
    echo clean
    return
  fi
  if [[ $offline != --offline-copy || $state != 'in production' ||
        ! -s $data/postmaster.pid || -L $data/postmaster.pid || ! -f $data/postmaster.pid ]]; then
    storage_error 'A cleanly stopped primary PostgreSQL 16 cluster is required. For interrupted stock installations use bash scripts/upgrade.sh after stopping all writers'
    return 1
  fi
  for path in standby.signal recovery.signal backup_label tablespace_map; do
    if [[ -e $data/$path || -L $data/$path ]]; then
      storage_error 'Replica, backup or incomplete PostgreSQL 16 source'
      return 1
    fi
  done
  local unsafe
  unsafe=$(find "$data" ! -type f ! -type d -print -quit) || return 1
  if [[ -n $unsafe ]]; then
    storage_error 'PostgreSQL 16 recovery requires a self-contained data directory'
    return 1
  fi
  echo recover
}

# Compare every regular file, including WAL, before and after the physical copy.
pg16_digest() (
  set -eo pipefail
  cd "$1" || exit 1
  find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum
)
