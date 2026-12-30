#!/usr/bin/env bash
# Exercise the shipped default on disposable data only. No operator Compose
# files, environment files, ports, container names or volumes are reused.
set -Eeuo pipefail
root=$(cd "$(dirname "$0")/../.." && pwd)
mode=${1:-full}
case "$mode" in
  full)
    : "${BACKEND_IMAGE:?Set the local test backend image}"
    : "${FRONTEND_IMAGE:?Set the local test frontend image}"
    : "${LEGACY_DUMP:?Provide the synthetic V45 dump from PostgresUpgradeTest}"
    [[ -s $LEGACY_DUMP ]] || exit 1 ;;
  --database-only|--crash) ;;
  *) exit 2 ;;
esac
umask 077
scratch=$(mktemp -d "${TMPDIR:-/tmp}/inboxbridge-transition.XXXXXXXX")
if [[ $mode == full ]]; then cp "$LEGACY_DUMP" "$scratch/fixture.dump"; fi
cp -R "$root/docker" "$scratch/docker"
cd "$scratch"
unset COMPOSE_FILE COMPOSE_ENV_FILES INBOXBRIDGE_REQUIRE_EXISTING_DATABASE INBOXBRIDGE_POSTGRES18_VOLUME
export COMPOSE_PROJECT_NAME="bridge-rehearsal-$(openssl rand -hex 12)"
project=$COMPOSE_PROJECT_NAME
cleanup_project() {
  [[ $PWD == "$scratch" || $PWD == "$scratch/fresh" ]] || return 1
  if [[ -f docker-compose.yml && ( $COMPOSE_PROJECT_NAME == "$project" || $COMPOSE_PROJECT_NAME == "$project-fresh" ) ]]; then
    docker compose down --volumes --remove-orphans >/dev/null 2>&1 || true
    if [[ -d certs ]]; then
      docker run --rm --network none --mount "type=bind,source=$PWD/certs,target=/certs" \
        alpine:3.25.1 sh -c 'rm -rf /certs/*' || true
    fi
  fi
}
cleanup() {
  cleanup_project
  cd "$root"
  rm -rf -- "$scratch"
}
trap cleanup EXIT
report_failure() {
  echo "Disposable Compose rehearsal failed at line $1" >&2
  docker compose logs --tail 40 postgres >&2 || true
}
trap 'report_failure "$LINENO"' ERR
write_settings() {
cat > .env <<ENV
PUBLIC_HOSTNAME=localhost
PUBLIC_BIND_ADDRESS=127.0.0.1
POLL_ENABLED=false
SECURITY_TOKEN_ENCRYPTION_KEY=$(openssl rand -base64 32)
ENV
}
write_settings
# The older release has the historical mount and no database identity file.
export LEGACY_PGDATA=/var/lib/postgresql/data
if [[ $mode != full ]]; then
  # Cover the second historical layout and let the upgrade stop a live server.
  LEGACY_PGDATA+=/pgdata
  # Create disposable mounts before Docker takes ownership of the fixture.
  mkdir -p certs/probe-{state,target,empty}
  chmod 711 certs/probe-target  # postgres must traverse the private mount root.
fi
cat > docker-compose.yml <<'YAML'
services:
  postgres:
    image: postgres:16.16
    environment:
      PGDATA: ${LEGACY_PGDATA}
      POSTGRES_USER: inboxbridge
      POSTGRES_PASSWORD: inboxbridge
      POSTGRES_DB: inboxbridge
    volumes:
      - postgres_data:/var/lib/postgresql/data
    healthcheck:
      test: [CMD, pg_isready, -h, 127.0.0.1, -U, inboxbridge]
      interval: 2s
      retries: 30
volumes:
  postgres_data:
YAML
sql() {
  docker compose exec -T postgres psql -XAtq -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge "$@"
}
check_transport() {
  docker compose exec -T postgres sh -s < "$root/scripts/security/test-postgres-tls.sh"
}
source_digest() {
  docker volume inspect "${project}_postgres_data" >/dev/null
  docker run --rm --network none --mount "type=volume,source=${project}_postgres_data,target=/original,readonly,volume-nocopy" \
    postgres:16.16 bash -euo pipefail -c 'cd /original; find . -type f -print0 | LC_ALL=C sort -z | xargs -0 sha256sum | sha256sum'
}
docker compose up -d --wait postgres
if [[ $mode == full ]]; then
  docker compose exec -T postgres pg_restore --single-transaction --exit-on-error --no-owner \
    -U inboxbridge -d inboxbridge < fixture.dump
else
  sql <<'SQL'
CREATE TABLE app_user (id bigserial PRIMARY KEY, username text);
INSERT INTO app_user (username) VALUES ('fixture');
CREATE TABLE imported_message (id bigserial PRIMARY KEY);
INSERT INTO imported_message DEFAULT VALUES;
CREATE TABLE flyway_schema_history (version text, success boolean);
INSERT INTO flyway_schema_history VALUES ('45', true);
SQL
fi
[[ $(sql -c 'SELECT max(version::int) FROM flyway_schema_history') == 45 ]] || exit 1
sql <<'SQL'
CREATE TABLE transition_probe (id bigserial PRIMARY KEY, payload bytea);
CHECKPOINT;
INSERT INTO transition_probe (payload) VALUES (decode('000102ff','hex'));
SQL
old_id=$(sql -c 'SELECT system_identifier FROM pg_control_system()')
if [[ $mode == full ]]; then
  # Hash a consistent stopped cluster for the byte-for-byte comparison.
  docker compose stop postgres
  before=$(source_digest)
elif [[ $mode == --crash ]]; then
  # Kill only the synthetic server, after the probe transaction committed.
  docker compose kill -s SIGKILL postgres
  docker compose down
  before=$(source_digest)
  docker run --rm --network none --mount "type=volume,source=${project}_postgres_data,target=/original,readonly,volume-nocopy" \
    postgres:16.16 bash -euo pipefail -c '
      test -s /original/pgdata/postmaster.pid
      LC_ALL=C pg_controldata /original/pgdata | grep -E "^Database cluster state: +in production$"'
fi

# Assemble the release file in this directory before invoking plain
# Compose. Use the actual packaged images and keep the test network private.
prepare_deployment() {
cp "$root/docker-compose.yml" base.yml
docker compose --profile migration -f base.yml config --format json > deployment.json
python3 - "$mode" <<'PY'
import json, os, sys
from pathlib import Path
config = json.loads(Path('deployment.json').read_text())
for service in config['services'].values():
    service.pop('container_name', None)
for name, image in [('inboxbridge', 'BACKEND_IMAGE'), ('inboxbridge-admin', 'FRONTEND_IMAGE')]:
    if sys.argv[1] != 'full':
        del config['services'][name]
        continue
    app = config['services'][name]
    app.pop('build')
    app.pop('ports', None)
    app['image'] = os.environ[image]
    app['pull_policy'] = 'never'
# Only synthetic sessions are traced. Check the server's selected key share
# before making any other connections to this backend.
if sys.argv[1] == 'full':
    config['services']['inboxbridge']['environment']['JAVA_TOOL_OPTIONS'] = '-Djavax.net.debug=ssl:handshake'
Path('docker-compose.yml').write_text(json.dumps(config))
PY
}
# Compose run --rm removes workers, so inspect daemon start events as well
# as the normal project graph. Each fixture has a unique project label.
worker_since=$(date +%s)
check_worker_starts() {
  local expected=$1 events service count
  sleep 1
  local until_time=$(date +%s)
  events=$(docker events --since "$worker_since" --until "$until_time" --filter type=container --filter event=start \
    --filter "label=com.docker.compose.project=$COMPOSE_PROJECT_NAME" \
    --format '{{index .Actor.Attributes "com.docker.compose.service"}}')
  grep -qx postgres <<<"$events" || { echo 'Missing Docker event history' >&2; return 1; }
  for service in postgres-export postgres-restore; do
    count=$(grep -cx "$service" <<<"$events" || true)
    [[ $count == "$expected" ]] || { echo "$service started $count times, expected $expected" >&2; return 1; }
  done
  worker_since=$until_time
  echo "Confirmed $expected start(s) per migration worker."
}
check_normal_graph() {
  local services images
  services=$(docker compose config --services)
  images=$(docker compose config --images)
  if grep -Eq '^postgres-(export|restore)$' <<<"$services" || grep -Eq '^postgres:16([.@]|$)' <<<"$images"; then
    echo 'Default Compose would start a migration worker or pull the old image' >&2
    exit 1
  fi
}
prepare_deployment
check_normal_graph
if [[ $mode == --crash ]]; then
  # Missing WAL must fail before recording a binding or staging a restore.
  # Build a broken fixture in an anonymous volume without touching our source.
  docker run --rm --network none \
    --mount "type=volume,source=${project}_postgres_data,target=/fixture,readonly,volume-nocopy" \
    --mount "type=bind,source=$PWD/docker,target=/opt/bridge,readonly" \
    --mount type=volume,target=/original,volume-nocopy \
    --tmpfs /upgrade --tmpfs /var/lib/inboxbridge-state postgres:16.16 bash -euo pipefail -c '
      tar -C /fixture --exclude="pgdata/pg_wal/*" -cf - pgdata | tar -C /original -xf -
      test -z "$(ls -A /original/pgdata/pg_wal)"
      if bash /opt/bridge/postgres-upgrade.sh prepare --offline-copy > /tmp/failed.log 2>&1; then
        exit 1
      fi
      grep "PostgreSQL 16 WAL recovery failed" /tmp/failed.log
      test -s /original/pgdata/postmaster.pid
      test -z "$(ls -A /upgrade)"
      test -z "$(ls -A /var/lib/inboxbridge-state)"'
  # Plain Compose lacks host-side evidence of an offline volume.
  if docker compose up -d --wait --wait-timeout 20 postgres > plain.log 2>&1; then
    echo 'Accepted an interrupted source without checking its mounts' >&2
    exit 1
  fi
  docker compose logs postgres | grep 'bash scripts/upgrade.sh'
  check_worker_starts 0
  # Even a read-only mount in an unrelated container must block recovery.
  for volume in "${project}_postgres_data" "${project}_postgres18_data"; do
    holder=$(docker run --rm -d --network none \
      --mount "type=volume,source=$volume,target=/original,readonly,volume-nocopy" \
      postgres:16.16 sleep 90)
    if bash "$root/scripts/upgrade.sh" > active.log 2>&1; then
      echo 'Accepted a migration volume still in use' >&2
      exit 1
    fi
    docker stop "$holder" >/dev/null
    grep -F "Another container is using PostgreSQL volume $volume." active.log
  done
  # A Compose override must not silently redirect the worker to a volume
  # other than the one the host checked. No worker may start on rejection.
  python3 - <<'PYTHON'
import json
from pathlib import Path
config = json.loads(Path('docker-compose.yml').read_text())
for mount in config['services']['postgres-export']['volumes']:
    if mount['target'] == '/original':
        mount['source'] = 'postgres18_data'
Path('mismatch.json').write_text(json.dumps(config))
PYTHON
  if COMPOSE_FILE=mismatch.json bash "$root/scripts/upgrade.sh" > mismatch.log 2>&1; then
    echo 'Accepted a mismatched export volume' >&2
    exit 1
  fi
  grep -F 'Migration worker mounts do not match' mismatch.log
  [[ $(source_digest) == "$before" ]]
  bash "$root/scripts/upgrade.sh" 2>&1 | tee recovery.log
  grep 'recovered and stopped cleanly on a private copy' recovery.log
else
  bash "$root/scripts/upgrade.sh" --no-build
fi
check_worker_starts 1
if [[ $mode != full ]]; then
  for attempt in {1..60}; do
    if [[ $(docker inspect -f '{{.State.Health.Status}}' "$(docker compose ps -q postgres)") == healthy ]]; then break; fi
    sleep 2
  done
  check_transport
  if docker compose exec -T -u postgres postgres test -x /root/inboxbridge-pg16; then
    echo 'PostgreSQL server can traverse the retained source' >&2
    exit 1
  fi
  test "$(sql -c 'SELECT username FROM app_user')" = fixture
  test "$(sql -c 'SELECT count(*) FROM imported_message')" = 1
  test "$(sql -c "SELECT encode(payload,'hex') FROM transition_probe")" = 000102ff
  test "$(sql -c "SELECT current_setting('server_version_num')::int / 10000")" = 18
  docker volume inspect "${project}_postgres_data" >/dev/null
  retained_id=$(docker run --rm --network none \
    --mount "type=volume,source=${project}_postgres_data,target=/original,readonly,volume-nocopy" \
    postgres:16.16 pg_controldata /original/pgdata | awk -F ': *' '/^Database system identifier:/ {print $2}')
  test -n "$old_id"
  test "$retained_id" = "$old_id"
  if [[ $mode == --crash ]]; then
    new_id=$(sql -c 'SELECT system_identifier FROM pg_control_system()')
    [[ $new_id != "$old_id" && -n $new_id ]]
    # WAL replay can advance a sequence past unused cached values.
    previous=$(sql -c 'SELECT last_value FROM transition_probe_id_seq')
    inserted=$(sql -c "INSERT INTO transition_probe(payload) VALUES (decode('abcd','hex')) RETURNING id")
    [[ $previous -ge 1 && $inserted -eq $((previous + 1)) ]]
    echo "Recovered sequence advanced from $previous to $inserted."
    bash "$root/scripts/upgrade.sh"
    docker compose up -d --wait postgres
    [[ $(sql -c 'SELECT system_identifier FROM pg_control_system()') == "$new_id" ]]
    [[ $(sql -c "SELECT string_agg(encode(payload,'hex'), ',' ORDER BY id) FROM transition_probe") == 000102ff,abcd ]]
    [[ $(source_digest) == "$before" ]]
    check_worker_starts 0
    echo 'Crash recovery retained committed data, later writes and the unchanged original.'
    exit 0
  fi
  docker compose down
  docker compose up -d --wait postgres
  check_worker_starts 0
  echo 'Nested cluster migrated once and restarted without either worker.'

  # Repeat only the offline workers with disposable mounts. Never start the
  # runtime or its healthcheck, and present an empty volume after restore.
  docker compose down
  # Replace entire mount definitions. Compose run -v can retain volume.nocopy
  # on a replacement bind mount, which Docker rejects.
  python3 - <<'PY'
import json
from pathlib import Path
config = json.loads(Path('docker-compose.yml').read_text())
for name in ('postgres-export', 'postgres-restore'):
    for mount in config['services'][name]['volumes']:
        if mount['target'] == '/var/lib/inboxbridge-state':
            mount['source'] = str(Path.cwd() / 'certs/probe-state')
        elif mount['source'] == 'postgres18_data':
            target = mount['target']
            mount.clear()
            mount.update(type='bind', target=target, source=str(Path.cwd() / 'certs/probe-target'))
Path('probe.json').write_text(json.dumps(config))
PY
  docker compose --profile migration -f probe.json run --rm --no-deps postgres-export
  docker compose --profile migration -f probe.json run --rm --no-deps postgres-restore
  if docker compose --profile migration -f probe.json run --rm --no-deps -v "$PWD/certs/probe-empty:/upgrade" \
      postgres-export > probe.log 2>&1; then
    echo 'Replayed the source after losing the target before its first healthcheck' >&2
    exit 1
  fi
  grep -q 'missing target' probe.log
  echo 'Missing verified target blocked before the first PostgreSQL 18 healthcheck.'
  exit 0
fi
verify() {
  local expected=$1
  for attempt in {1..90}; do
    if [[ $(sql -c "SELECT max(version::int) FROM flyway_schema_history WHERE success") -ge 75 ]] &&
       [[ $(sql -c "SELECT count(*) FROM pg_stat_ssl WHERE ssl AND version='TLSv1.3'") -gt 0 ]]; then
      break
    fi
    sleep 2
  done
  [[ $(sql -c 'SHOW server_version_num') == 18???? ]] || exit 1
  [[ $(sql -c "SELECT max(version::int) FROM flyway_schema_history WHERE success") -ge 75 ]] || exit 1
  [[ $(sql -c "SELECT count(*) FROM pg_stat_ssl WHERE ssl AND version='TLSv1.3'") -gt 0 ]] || exit 1
  [[ $(sql -c "SELECT count(*) FROM app_user WHERE username='admin' AND user_handle='legacy-handle' AND password_hash='synthetic-hash'") == 1 ]] || exit 1
  [[ $(sql -c "SELECT count(*) FROM imported_message WHERE source_message_key='uid-1' AND destination_identity_key='destination' AND gmail_message_id='message'") == 1 ]] || exit 1
  [[ $(sql -c "SELECT string_agg(encode(payload,'hex'), ',' ORDER BY id) FROM transition_probe") == "$expected" ]] || exit 1
  [[ $(source_digest) == "$before" ]] || exit 1
  docker compose logs --no-color --no-log-prefix inboxbridge | python3 "$root/scripts/validation/check-jdbc-handshake.py"
  check_transport
  docker compose exec -T postgres sh -s < "$root/scripts/security/test-post-quantum.sh"
  docker compose exec -T postgres bash -euo pipefail -c '
    printf "GET /api/health/summary HTTP/1.1\r\nHost: inboxbridge-admin\r\nConnection: close\r\n\r\n" |
      timeout 15 openssl s_client -connect inboxbridge-admin:8443 -servername inboxbridge-admin \
        -CAfile /etc/inboxbridge/certs/ca.crt -verify_return_error -verify_hostname inboxbridge-admin -quiet |
      grep "^HTTP/1.1 200 " >/dev/null'
}
verify 000102ff
new_id=$(sql -c 'SELECT system_identifier FROM pg_control_system()')
[[ -n $new_id && $new_id != "$old_id" ]] || exit 1
[[ $(sql -c "INSERT INTO transition_probe(payload) VALUES (decode('abcd','hex')) RETURNING id") == 2 ]] || exit 1
docker compose down && docker compose up -d
verify 000102ff,abcd
check_worker_starts 0
[[ $(sql -c 'SELECT system_identifier FROM pg_control_system()') == "$new_id" ]] || exit 1
docker compose down

# Simulate a missing target by selecting a different, empty volume. Never
# delete the migrated cluster to induce a failure.
python3 - <<'PY'
from pathlib import Path
import json
config = json.loads(Path('docker-compose.yml').read_text())
config['volumes']['postgres18_data']['name'] += '_missing'
Path('missing.json').write_text(json.dumps(config))
PY
if docker compose -f missing.json up -d --wait --wait-timeout 20 postgres; then
  echo 'Missing 18 target was silently replaced' >&2
  exit 1
fi
docker compose -f missing.json logs postgres | grep 'missing target'
check_worker_starts 0
docker compose -f missing.json down
docker volume rm "${project}_postgres18_data_missing" >/dev/null
[[ $(source_digest) == "$before" ]] || exit 1
echo 'PostgreSQL 16 to 18 automatic upgrade, JDBC hybrid TLS, restart, original volume and missing target checks passed.'

# Exercise initialization separately. Reuse the same images, never the source
# project, keys, certificates, volumes or database identity.
(
  mkdir fresh
  cd fresh
  export COMPOSE_PROJECT_NAME="$project-fresh"
  trap cleanup_project EXIT
  cp -R "$root/docker" docker
  write_settings
  echo 'INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto' >> .env
  prepare_deployment
  check_normal_graph
  # Recreate the database before the backend ever gets to run Flyway.
  docker compose up -d --wait postgres
  fresh_id=$(sql -c 'SELECT system_identifier FROM pg_control_system()')
  docker compose exec -T postgres test -s /var/lib/inboxbridge-state/18.bootstrap
  docker compose down
  docker compose up -d
  for attempt in {1..90}; do
    if [[ $(sql -c 'SELECT count(*) FROM app_user' 2>/dev/null) == 1 ]]; then break; fi
    sleep 2
  done
  [[ $(sql -c 'SHOW server_version_num') == 18???? ]] || exit 1
  initial=$(sql -c "SELECT user_handle FROM app_user WHERE username='admin'")
  [[ -n $initial ]] || exit 1
  [[ $(sql -c 'SELECT system_identifier FROM pg_control_system()') == "$fresh_id" ]] || exit 1
  docker compose exec -T postgres bash /opt/inboxbridge/docker/postgres-healthcheck.sh
  docker compose exec -T postgres test ! -e /var/lib/inboxbridge-state/18.bootstrap
  check_transport
  docker compose down && docker compose up -d
  check_transport
  [[ $(sql -c "SELECT user_handle FROM app_user WHERE username='admin'") == "$initial" ]] || exit 1
  check_worker_starts 0
  bash "$root/scripts/upgrade.sh" --no-build
  docker compose up -d --wait postgres
  [[ $(sql -c 'SELECT system_identifier FROM pg_control_system()') == "$fresh_id" ]]
  check_worker_starts 0
  echo 'Fresh 18 installation and restarts retained the original account without migration workers.'
)
