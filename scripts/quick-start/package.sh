#!/usr/bin/env bash
# Use only the Compose runtime files of the release matching the pinned images.
set -euo pipefail
cd "$(dirname "$0")/../.."
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
dir="$work/inboxbridge-quickstart"
mkdir -p "$dir/docker"
root=$PWD
(cd "$work" && python3 "$root/scripts/quick-start/release.py" "${QUICKSTART_TAG:?}")
mv "$work/compose.local.yaml" "$dir/"
cp scripts/quick-start/start.sh "$dir/"
cp quickstart-release/docker-compose.yml "$dir/compose.yaml"
cp quickstart-release/LICENSE "$dir/"
cp quickstart-release/docker/{cert-init.sh,postgres-entrypoint.sh,postgres-healthcheck.sh,postgres-storage.sh,postgres-upgrade.sh,postgres-manifest.sql} "$dir/docker/"
(cd "$work" && zip -qr inboxbridge-quickstart.zip inboxbridge-quickstart)
mv "$work/inboxbridge-quickstart.zip" "$work/index.html" site/
