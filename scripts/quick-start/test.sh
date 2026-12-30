#!/usr/bin/env bash
# Only run on a disposable GitHub runner. Never reuse a developer's Compose project.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
root=$PWD
work=$(mktemp -d)
unzip -q site/inboxbridge-quickstart.zip -d "$work"
cd "$work/inboxbridge-quickstart"
test ! -e .env
test ! -e private
test ! -d src
test ! -f Dockerfile
test ! -d admin-ui
bash start.sh
test ! -e .env
test "$(stat -c '%a' private/token.key)" == 600
first=$(sha256sum private/token.key)
healthy() {
  curl --noproxy '*' --fail --silent --show-error --retry 30 --retry-all-errors --retry-delay 2 \
    --cacert certs/ca.crt https://localhost:3000/api/health/summary | grep -q '"UP"'
  curl --noproxy '*' --fail --silent --show-error --cacert certs/ca.crt https://localhost:3000/ >/dev/null
}
healthy
for name in inboxbridge postgres; do
  id=$(docker ps -q --filter label=com.docker.compose.project=inboxbridge-quickstart --filter "label=com.docker.compose.service=$name")
  test -n "$id"
  test -z "$(docker port "$id")"
done
test "$(docker port inboxbridge-quickstart-inboxbridge-admin-1 8443/tcp)" == 127.0.0.1:3000
bash start.sh stop
mv private/token.key private/backup
if bash start.sh; then echo 'Missing key was accepted' >&2; exit 1; fi
test ! -e private/token.key
mv private/backup private/token.key
bash start.sh
healthy
test "$first" == "$(sha256sum private/token.key)"
bash start.sh stop
echo 'Quick start passed with loopback HTTPS, no .env, private database and stable key.'

# Exercise the other path on the page with a fresh project and the actual
# generator. Keep its temporary configuration out of the checkout and logs.
cd "$root"
mkdir "$work/manual"
cp -R quickstart-release/{docker,docker-compose.yml,docker-compose.images.yml} "$work/manual/"
node --input-type=module - "$work/manual/.env" <<'JS'
import { randomBytes } from 'node:crypto'
import { writeFileSync } from 'node:fs'
import { generateEncryptionKey, generateEnvText } from './site/config-generator.mjs'
const encryptionKey = generateEncryptionKey(randomBytes(32))
writeFileSync(process.argv[2], generateEnvText({ encryptionKey }), { flag: 'wx', mode: 0o600 })
JS
cd "$work/manual"
export INBOXBRIDGE_BACKEND_IMAGE=ghcr.io/tdferreira/inboxbridge-backend:${QUICKSTART_TAG:?}
export INBOXBRIDGE_FRONTEND_IMAGE=ghcr.io/tdferreira/inboxbridge-frontend:${QUICKSTART_TAG:?}
docker compose -f docker-compose.yml -f docker-compose.images.yml up -d --no-build
healthy
test "$(docker port inboxbridge-admin 8443/tcp)" == 127.0.0.1:3000
test -z "$(docker port inboxbridge)"
test -z "$(docker port inboxbridge-postgres)"
docker compose -f docker-compose.yml -f docker-compose.images.yml stop --timeout 120
echo 'The manual image setup passed with the generated starter configuration.'
