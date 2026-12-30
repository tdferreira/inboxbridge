#!/usr/bin/env bash
# Only run on a disposable GitHub runner. Never reuse a developer's Compose project.
set -euo pipefail
[[ ${GITHUB_ACTIONS:-} == true && ${RUNNER_ENVIRONMENT:-} == github-hosted ]]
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
