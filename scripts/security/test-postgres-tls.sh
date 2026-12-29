#!/bin/sh
# Run inside a disposable Compose database with synthetic credentials only.
set -eu
export PGUSER=inboxbridge PGDATABASE=inboxbridge PGCONNECT_TIMEOUT=5 PGGSSENCMODE=disable
export PGPASSWORD="${POSTGRES_PASSWORD:?Missing fixture password}"

# A missing password, failed DNS lookup or dead server must never pass the test.
for peer in postgres 127.0.0.1; do
  if result=$(PGSSLMODE=disable psql -XwAt -h "$peer" -c 'SELECT 1' 2>&1); then
    echo "PostgreSQL accepted plaintext TCP on $peer" >&2
    exit 1
  fi
  case "$result" in
    *"pg_hba.conf rejects connection"*) ;;
    *) printf 'Unexpected PostgreSQL error on %s: %s\n' "$peer" "$result" >&2; exit 1 ;;
  esac
done

encrypted=$(PGSSLMODE=verify-full PGSSLROOTCERT=/etc/inboxbridge/certs/ca.crt \
  psql -XwAt -h postgres -c 'SELECT ssl FROM pg_stat_ssl WHERE pid = pg_backend_pid()')
test "$encrypted" = t
test "$(psql -XwAt -h /var/run/postgresql -c 'SELECT inet_client_addr() IS NULL')" = t
echo 'PostgreSQL rejected plaintext on the Compose network and loopback. Verified TLS and socket access passed.'
