#!/bin/sh
# Exercise release images on a disposable stack, without operator .env or data.
set -eu
root=$(CDPATH= cd -- "$(dirname -- "$0")/../.." && pwd)
: "${BACKEND_IMAGE:?Set BACKEND_IMAGE}"
: "${FRONTEND_IMAGE:?Set FRONTEND_IMAGE}"
task_tmp=$(mktemp -d "${TMPDIR:-/tmp}/inboxbridge-image-smoke.XXXXXX")
task_project="image-smoke-$(date +%s)-$$"
compose() { docker compose --project-directory "$task_tmp" --env-file "$task_tmp/.env" -p "$task_project" -f "$task_tmp/compose.json" "$@"; }
unset INBOXBRIDGE_POSTGRES18_VOLUME INBOXBRIDGE_REQUIRE_EXISTING_DATABASE
cleanup() {
  if [ -f "$task_tmp/compose.json" ]; then compose down --volumes --remove-orphans >/dev/null 2>&1 || true; fi
  # Only discard a copy that the rehearsal created from this exact temporary project.
  if [ -n "${INBOXBRIDGE_POSTGRES18_VOLUME:-}" ] &&
     [ "$(docker volume inspect -f '{{index .Labels "dev.inboxbridge.source"}}' "$INBOXBRIDGE_POSTGRES18_VOLUME")" = "${task_project}_postgres_data" ]; then
    docker volume rm "$INBOXBRIDGE_POSTGRES18_VOLUME" >/dev/null
  fi
  # Linux bind mounts retain root ownership from cert-init. Remove only this
  # disposable certificate directory using its existing bootstrap image.
  if [ -d "$task_tmp/certs" ]; then
    docker run --rm --network none --read-only --cap-drop ALL \
      --security-opt no-new-privileges \
      --mount "type=bind,source=$task_tmp/certs,target=/certs" \
      alpine:3.25.1 sh -c 'rm -rf /certs/*'
  fi
  rm -rf "$task_tmp"
}
trap cleanup EXIT
trap 'exit 130' INT
trap 'exit 143' HUP TERM
chmod 700 "$task_tmp"
cp "$root/docker-compose.yml" "$task_tmp/base.yaml"
cp -R "$root/docker" "$task_tmp/docker"
(umask 077; {
  echo 'PUBLIC_HOSTNAME=localhost'
  echo 'PUBLIC_PORT=3000'
  echo 'PUBLIC_BIND_ADDRESS=127.0.0.1'
  echo 'POLL_ENABLED=false'
  echo 'INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto'
  echo 'SECURITY_ALLOW_ENV_MANAGED_MAILBOX_SECRETS=false'
  printf 'SECURITY_TOKEN_ENCRYPTION_KEY='
  openssl rand -base64 32
} > "$task_tmp/.env")
docker compose --project-directory "$task_tmp" --env-file "$task_tmp/.env" -p "$task_project" \
  -f "$task_tmp/base.yaml" -f "$task_tmp/docker/compose.postgres16.yaml" config --format json > "$task_tmp/resolved.json"
python3 - "$task_tmp" <<'PY'
import json, os, sys
from pathlib import Path
root=Path(sys.argv[1]); data=json.loads((root/'resolved.json').read_text())
for service in data['services'].values():
    service.pop('container_name',None)
    service.pop('build',None)
    service.pop('pull_policy',None)
data['services']['inboxbridge']['image']=os.environ['BACKEND_IMAGE']
data['services']['inboxbridge-admin']['image']=os.environ['FRONTEND_IMAGE']
data['services']['inboxbridge-admin']['ports']=[{'target':8443,'published':'0','host_ip':'127.0.0.1','protocol':'tcp'}]
(root/'compose.json').write_text(json.dumps(data))
PY
if [ -n "${LEGACY_DUMP:-}" ]; then
  # Restore a v0.1.0 fixture before starting any application container.
  test -s "$LEGACY_DUMP"
  compose up -d --wait postgres
  compose exec -T postgres pg_restore --single-transaction --exit-on-error --no-owner \
    -U inboxbridge -d inboxbridge < "$LEGACY_DUMP"
  test "$(compose exec -T postgres psql -XAt -U inboxbridge -d inboxbridge -c \
    'SELECT max(version::int) FROM flyway_schema_history')" = 45
  legacy_id=$(compose exec -T postgres psql -XAt -U inboxbridge -d inboxbridge -c \
    'SELECT system_identifier FROM pg_control_system()')
  test -n "$legacy_id"
  compose down
  docker run --rm --network none --mount "type=bind,source=$task_tmp/certs/database-state,target=/state" \
    alpine:3.25.1 mv /state/16 /state/16.previous
  # Older deployments predate the first-install option in the template.
  python3 - "$task_tmp/compose.json" <<'PY'
import json, sys
from pathlib import Path
path = Path(sys.argv[1])
config = json.loads(path.read_text())
config['services']['postgres']['environment']['INBOXBRIDGE_REQUIRE_EXISTING_DATABASE'] = '1'
path.write_text(json.dumps(config))
PY
fi
compose up -d
# Check the effective JVM configuration, including images started with CMD overrides.
compose exec -T inboxbridge java -version > "$task_tmp/java-version.txt" 2>&1
python3 "$root/scripts/security/check-java-runtime.py" < "$task_tmp/java-version.txt"
# The certificate directory is root-owned; export only its public trust anchor.
compose cp cert-init:/certs/ca.crt "$task_tmp/public-ca.crt"
check_stack() {
  address=$(compose port inboxbridge-admin 8443)
  # The generated frontend certificate covers localhost, not its mapped IP.
  base_url="https://localhost:${address##*:}"
  ready=false
  for attempt in $(seq 1 90); do
    if [ -f "$task_tmp/public-ca.crt" ] && curl --noproxy '*' --max-time 10 -fsS --cacert "$task_tmp/public-ca.crt" \
      "$base_url/api/health/summary" > "$task_tmp/health.json" 2>/dev/null; then ready=true; break; fi
    sleep 2
  done
  if [ "$ready" != true ]; then compose logs --tail 60; exit 1; fi
  compose exec -T postgres sh -s < "$root/scripts/security/test-postgres-tls.sh"
  compose exec -T postgres sh -s < "$root/scripts/security/test-post-quantum.sh"
  python3 - "$task_tmp/health.json" <<'PY'
import json, sys
assert json.load(open(sys.argv[1])) == {'status':'UP'}
PY
}
check_stack
python3 "$root/scripts/security/test-runtime.py" --base-url "$base_url" --ca-file "$task_tmp/public-ca.crt" \
  RuntimeSecurityTests.test_browser_permissions_policy
curl --noproxy '*' --max-time 10 -fsS --cacert "$task_tmp/public-ca.crt" "$base_url/" > "$task_tmp/index.html"
python3 - "$task_tmp/index.html" <<'PY'
from pathlib import Path
import sys
assert '<html' in Path(sys.argv[1]).read_text()
PY
python3 "$root/scripts/security/test-runtime.py" --base-url "$base_url" --ca-file "$task_tmp/public-ca.crt" \
  RuntimeSecurityTests.test_workspace_deep_links
for service in inboxbridge inboxbridge-admin; do
  test "$(compose exec -T "$service" id -u)" != 0
  compose exec -T "$service" sh -c 'test ! -e /etc/inboxbridge/certs/ca.key'
done
for service in inboxbridge postgres; do
  container=$(compose ps -q "$service")
  docker inspect --format '{{json .HostConfig.PortBindings}}' "$container" > "$task_tmp/ports.json"
  python3 - "$task_tmp/ports.json" <<'PY'
import json, sys
assert not json.load(open(sys.argv[1]))
PY
done
printf '%s\n' 'Release images: verified HTTPS health/UI, non-root users, CA-key isolation and no backend/database host ports.'

# Use real Flyway tables in an isolated deployment with polling disabled.
compose stop inboxbridge-admin inboxbridge
compose exec -T postgres psql -X -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge <<'SQL'
INSERT INTO imported_message (source_account_id, source_message_key, raw_sha256,
  gmail_message_id, imported_at, destination_identity_key, content_sanitized)
VALUES ('test-upgrade', 'uid-42', repeat('a',64), 'test-message', now(), 'synthetic', true);
CREATE TABLE migration_probe (id bigserial PRIMARY KEY, payload bytea);
INSERT INTO migration_probe (payload) VALUES (decode('000102ff','hex'));
SQL
source_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$(compose ps -q postgres)")
test "$source_volume" = "${task_project}_postgres_data"
cluster_id() {
  compose exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge \
    -c 'SELECT system_identifier FROM pg_control_system()'
}
check_data() {
  if [ -n "${LEGACY_DUMP:-}" ]; then
    test "$(compose exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge -c "
      SELECT count(*) FROM imported_message WHERE source_message_key='uid-1'
        AND destination_identity_key='destination' AND gmail_message_id='message'
        AND EXISTS (SELECT FROM app_user WHERE username='admin' AND user_handle='legacy-handle'
                     AND password_hash='synthetic-hash')")" = 1
  fi
  test "$(compose exec -T postgres psql -XAt -v ON_ERROR_STOP=1 -U inboxbridge -d inboxbridge -c "
    SELECT current_setting('server_version_num')::int / 10000,
           (SELECT count(*) FROM imported_message WHERE source_account_id='test-upgrade' AND content_sanitized),
           (SELECT encode(payload,'hex') FROM migration_probe WHERE id=1),
           (SELECT last_value FROM migration_probe_id_seq),
           (SELECT user_handle FROM app_user WHERE username='admin')")" = "$1|1|000102ff|1|$admin_handle"
}
admin_handle=$(compose exec -T postgres psql -XAt -U inboxbridge -d inboxbridge -c "SELECT user_handle FROM app_user WHERE username='admin'")
test -n "$admin_handle"
original_id=$(cluster_id)
test -n "$original_id"
if [ -n "${LEGACY_DUMP:-}" ]; then test "$original_id" = "$legacy_id"; fi
# The 16 healthcheck rebinds the legacy cluster after the marker was moved.
test "$(compose exec -T postgres cat /var/lib/inboxbridge-state/16)" = "$original_id"
check_data 16
compose down && compose up -d
check_stack
test "$(cluster_id)" = "$original_id"
check_data 16
echo 'Plain Compose down/up retained cluster, account, import, binary data and sequence.'
if bash "$root/scripts/upgrade-postgres18.sh" --copy-stopped-volume "$source_volume"; then
  echo 'Migration accepted a live source' >&2
  exit 1
fi
compose down
bash "$root/scripts/upgrade-postgres18.sh" --copy-stopped-volume "$source_volume" > "$task_tmp/upgrade-result"
INBOXBRIDGE_POSTGRES18_VOLUME=$(sed -n 's/^INBOXBRIDGE_POSTGRES18_VOLUME=//p' "$task_tmp/upgrade-result")
test -n "$INBOXBRIDGE_POSTGRES18_VOLUME"
export INBOXBRIDGE_POSTGRES18_VOLUME
compose -f "$task_tmp/docker/compose.postgres18.yaml" up -d --no-build
check_stack
check_data 18
new_id=$(cluster_id)
test "$new_id" != "$original_id"
compose -f "$task_tmp/docker/compose.postgres18.yaml" down
compose -f "$task_tmp/docker/compose.postgres18.yaml" up -d
check_stack
test "$(cluster_id)" = "$new_id"
check_data 18
test "$(compose exec -T postgres psql -XAt -U inboxbridge -d inboxbridge -c "SELECT nextval('migration_probe_id_seq')")" = 2
compose -f "$task_tmp/docker/compose.postgres18.yaml" down
# Rollback here is safe because the test stack has no external writers or delivery.
docker run --rm --network none --mount "type=bind,source=$task_tmp/certs/database-state,target=/state" \
  alpine:3.25.1 mv /state/18 /state/18.rollback
saved_target=$INBOXBRIDGE_POSTGRES18_VOLUME
unset INBOXBRIDGE_POSTGRES18_VOLUME
compose up -d --no-build
INBOXBRIDGE_POSTGRES18_VOLUME=$saved_target
check_stack
test "$(cluster_id)" = "$original_id"
check_data 16
echo 'PostgreSQL 16 to 18 migration, TLS, stored data, sequences and rollback verified.'
