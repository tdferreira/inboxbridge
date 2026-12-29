#!/bin/bash
set -euo pipefail
source "$(dirname "$0")/postgres-storage.sh"

root=/var/lib/postgresql
state=/var/lib/inboxbridge-state
options=()
case "$PG_MAJOR" in
  16)
    if [[ -n ${INBOXBRIDGE_POSTGRES18_VOLUME:-} ]]; then
      storage_error 'PostgreSQL 18 was selected but the Compose override is missing'
    fi
    PGDATA=$(select_pg16 "$root/data" "$PGDATA" "$state" /etc/inboxbridge/certs \
      "${INBOXBRIDGE_REQUIRE_EXISTING_DATABASE:-1}")
    export PGDATA
    if [[ -e $PGDATA/PG_VERSION ]]; then
      touch /run/inboxbridge-require-data
    fi
    ;;
  18)
    if [[ $PGDATA != "$root/18/docker" ]]; then
      storage_error 'Unexpected PostgreSQL 18 data directory'
    fi
    if [[ ${INBOXBRIDGE_POSTGRES18_AUTOMATIC:-} == 1 ]]; then
      [[ -z ${INBOXBRIDGE_POSTGRES18_VOLUME:-} ]] || storage_error 'Conflicting PostgreSQL 18 selections'
      check_automatic_pg18 "$root" "$state" /etc/inboxbridge/certs "${INBOXBRIDGE_REQUIRE_EXISTING_DATABASE:-1}"
      if [[ ! -e $PGDATA/PG_VERSION ]]; then touch /run/inboxbridge-new-install; fi
    else
      [[ -n ${INBOXBRIDGE_POSTGRES18_VOLUME:-} ]] || storage_error 'Use the explicit PostgreSQL 18 upgrade procedure'
      check_upgraded_pg18 "$root"
      check_selection "$state" 18 "$PGDATA"
    fi
    # OpenSSL 3.5 preference tiers retain secure classical compatibility.
    options=(-c ssl_groups=X25519MLKEM768/X25519:prime256v1)
    ;;
  *) storage_error "Unsupported PostgreSQL major $PG_MAJOR" ;;
esac

# Keep TLS files out of PGDATA, including during initdb on a fresh volume.
tls=$(mktemp -d /run/inboxbridge-postgres.XXXXXXXX)
install -m 600 -o postgres -g postgres /etc/inboxbridge/certs/postgres.crt "$tls/server.crt"
install -m 600 -o postgres -g postgres /etc/inboxbridge/certs/postgres.key "$tls/server.key"
# HBA uses the first match. Reject plaintext before the image's host rules,
# including loopback and physical replication. Keep the cluster's socket and
# TLS authentication rules intact, even on previously initialized volumes.
cat > "$tls/pg_hba.conf" <<HBA
hostnossl all all all reject
hostnossl replication all all reject
include "$PGDATA/pg_hba.conf"
HBA
chmod 600 "$tls/pg_hba.conf"
chown postgres:postgres "$tls/pg_hba.conf"
chown postgres:postgres "$tls"

exec /usr/local/bin/docker-entrypoint.sh postgres \
  -c hba_file="$tls/pg_hba.conf" \
  -c ssl=on \
  -c ssl_cert_file="$tls/server.crt" \
  -c ssl_key_file="$tls/server.key" "${options[@]}"
