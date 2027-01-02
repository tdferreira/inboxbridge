# Setup Guide

This document is the clearest path to a working local InboxBridge deployment.

## What You Need Installed

- Docker
- Docker Compose
- OpenSSL

Optional but useful:

- a modern browser with passkey/WebAuthn support
- a Google Cloud account if you want Gmail API access
- a Microsoft Entra / Azure account if you want Microsoft OAuth for Outlook source or destination accounts
- a real hostname or additional certificate SANs if you plan to open InboxBridge from other devices on your LAN or tailnet

## Minimum Local Bootstrap

These steps are for a new installation only. For an existing installation,
keep the original configuration and [follow the upgrade steps](#upgrade-an-existing-installation).

1. Copy the example environment file.
2. Generate an encryption key.
3. Start Docker Compose.

```bash
cp .env.example .env
openssl rand -base64 32
docker compose up --build
```

`docker compose up --build` is the reliable path for rebuilding the stack before manual testing, but the admin UI image no longer runs the full frontend Vitest suite by default during that build because the suite can hang after printing successful output inside containerized builds. Frontend tests still run in CI, and you can opt into in-image frontend tests with `--build-arg RUN_TESTS=true` when you explicitly want that extra validation step.

`.env.example` contains the minimum local bootstrap values uncommented, so
for a first run you normally only need to paste the generated encryption key
into `SECURITY_TOKEN_ENCRYPTION_KEY`.

The minimum local bootstrap values are:

```dotenv
INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto
JDBC_URL=jdbc:postgresql://postgres:5432/inboxbridge?sslmode=verify-full&sslrootcert=/etc/inboxbridge/certs/ca.crt
JDBC_USERNAME=inboxbridge
JDBC_PASSWORD=inboxbridge
PUBLIC_HOSTNAME=localhost
PUBLIC_PORT=3000
SECRET_PROVIDER_MODE=LOCAL
SECURITY_TOKEN_ENCRYPTION_KEY=<base64-32-byte-key>
SECURITY_TOKEN_ENCRYPTION_KEY_ID=v1
```

If you set `JDBC_URL` in an existing installation, check that it uses
`sslmode=verify-full` with the correct CA file and a hostname on the database
certificate. An explicit URL overrides the default and is never rewritten.
The bundled PostgreSQL server rejects unencrypted TCP connections, including
loopback, on fresh installs, upgrades and restarts. Remove any `sslmode=disable`
override before updating. Local maintenance commands still use Unix sockets.

InboxBridge prefers hybrid X25519MLKEM768 key exchange in TLS 1.3, retaining
verified classical TLS for peers without hybrid support. Keep the Temurin and
OpenSSL named group defaults. If you terminate HTTPS at an external reverse
proxy, configure hybrid TLS there too. Existing CA and leaf certificates
continue to authenticate endpoints with RSA. No CA rotation is required.
PostgreSQL 18 prefers X25519MLKEM768 with the bundled client. If the
old template set `JDBC_URL=jdbc:postgresql://postgres:5432/inboxbridge`,
use the current example URL to require hostname and CA verification.
See [TLS connection warnings](#tls-connection-warnings) for browser and proxy behavior.

When you later rotate the local encryption key, move the previous key into
`SECURITY_TOKEN_ENCRYPTION_LEGACY_KEYS` as a comma-separated
`keyId:base64Key` entry list so existing encrypted records remain readable
until they are rewritten under the new active key.

InboxBridge now also supports a safety cooldown for the admin-side
`Re-encrypt stored secrets` workflow:

- `SECURITY_SECRET_REENCRYPTION_COOLDOWN` defines how long a queued
  re-encryption request waits before execution
- the default is `PT12H`
- `PT0S` disables the cooldown and makes the action run immediately
- `SECURITY_SECRET_REENCRYPTION_ALLOW_IMMEDIATE_OVERRIDE=true` exposes a
  testing-only checkbox in the admin dialog that bypasses the cooldown for the
  current request

Leave the immediate override disabled in normal deployments. It exists so
manual testing and local validation do not require waiting through the full
cooldown window.

`SECRET_PROVIDER_MODE` now makes the secret-custody path explicit. `LOCAL`
keeps the existing AES-GCM local-key flow, `OPENBAO_TRANSIT` and
`VAULT_TRANSIT` use a Vault-compatible transit provider for new encrypted
writes and provider-health checks, and `SPLIT_KEY` now combines the local AES
key with a transit provider so stored UI-managed secrets require both trust
domains. Split-key mode currently requires `SECURITY_TOKEN_ENCRYPTION_KEY`
plus `SECRET_PROVIDER_SPLIT_SECONDARY_MODE=OPENBAO_TRANSIT|VAULT_TRANSIT`
and the corresponding transit settings for the selected secondary provider.

By default, InboxBridge derives its canonical browser URL as
`https://${PUBLIC_HOSTNAME}:${PUBLIC_PORT}`. You can still set
`PUBLIC_BASE_URL` explicitly if the public URL needs a different scheme or a
more custom shape than that derived default.

After startup:

- admin UI: `https://localhost:3000`
- remote control page: `https://localhost:3000/remote`
- backend HTTPS: `https://inboxbridge:8443` (internal Docker network)
- backend and PostgreSQL stay on the internal Docker network by default, so only the HTTPS frontend is published to the host

The example environment explicitly binds a fresh installation to loopback
(`PUBLIC_BIND_ADDRESS=127.0.0.1`). Change the initial admin password before
setting this variable to a LAN/tailnet address or `0.0.0.0` for remote access.
For compatibility, an existing installation without this variable keeps the
previous all-interface binding, so upgrades do not break configured LAN or
Tailscale URLs. The public browser URL remains controlled
by `PUBLIC_HOSTNAME`, `PUBLIC_PORT` and optional `PUBLIC_BASE_URL`; the bind
address controls which host interfaces accept connections.

Java and Nginx run without root privileges. `cert-init` retains the CA signing
key in the top-level certificate directory and publishes separate `backend/`,
`frontend/` and `postgres/` directories containing only that service's leaf key,
certificate and the public CA. Keep the entire `certs/` directory protected in
backups; do not mount its top level into an application container. Existing
certificates are reused when their configured hostnames still match.

Nginx replaces client-supplied forwarding headers. The backend accepts client
addresses only from `SECURITY_AUTH_TRUSTED_PROXY_ADDRESSES` (default
`127.0.0.1,::1,inboxbridge-admin`), rather than trusting every private address.
If adding a proxy, explicitly configure its immediate peer address/name and
sanitize forwarded headers there. Authentication routes have per-IP burst
limits; API requests are limited to 256 KiB bodies and 16 KiB headers.

If you want the generated self-signed certs to cover extra LAN or Tailscale hostnames, set:

```dotenv
TLS_FRONTEND_CERT_HOSTNAMES=inboxbridge.local,inboxbridge.your-tailnet.ts.net
TLS_BACKEND_CERT_HOSTNAMES=inboxbridge.local,inboxbridge.your-tailnet.ts.net
TLS_POSTGRES_CERT_HOSTNAMES=inboxbridge.local,inboxbridge.your-tailnet.ts.net
```

`cert-init` always includes `localhost`, the internal Docker service names, and
the hostname from `PUBLIC_BASE_URL` or the derived `PUBLIC_HOSTNAME` /
`PUBLIC_PORT` base URL; these variables add more SAN entries on top. If the
expected SAN list changes later, `cert-init` regenerates the self-signed
frontend, backend, and PostgreSQL certs automatically.

For passkeys/WebAuthn, prefer one canonical hostname everywhere instead of mixing unrelated hostnames such as `raspberrypi.local` and `something.ts.net`. One `SECURITY_PASSKEY_RP_ID` cannot span unrelated domains.

After the stack creates or refreshes the generated certs, trust `certs/ca.crt` on every browser/device that will open InboxBridge. Otherwise the browser will still treat the site as having a TLS error even if the hostname is present in the SAN list.

## Back Up And Recover Your Deployment

Back up both the PostgreSQL data and the deployment configuration before every
upgrade and on a regular schedule. The database stores encrypted mailbox and
OAuth secrets, while `.env` contains the key material needed to decrypt them.
A database-only backup is therefore not sufficient for recovery. Keep both
backup files encrypted and outside the InboxBridge host when practical.

For an upgrade, stop both application services first so the dump includes the
last committed writes. Keep PostgreSQL running until the backup finishes.
Use a fresh private directory for each backup and copy it off the host.
Keep external transit keys, access policies and legacy keys available too.
A UI configuration export cannot restore import history or the whole database.

Create the backup from the original deployment directory:

```bash
set -eu
umask 077
docker compose stop inboxbridge-admin inboxbridge
mkdir -p backups
backup=$(mktemp -d backups/before-upgrade.XXXXXXXX)
docker compose exec -T postgres pg_dump --format=custom -U inboxbridge inboxbridge > "$backup/database.dump"
docker compose exec -T postgres pg_restore --list < "$backup/database.dump" > "$backup/contents.txt"
tar -czf "$backup/config.tar.gz" .env certs
(cd "$backup" && sha256sum database.dump config.tar.gz > checksums && sha256sum -c checksums)
echo "$backup"
```

If the PostgreSQL volume or database has been deleted, recover it from a
matching backup before starting the InboxBridge backend. Restore the `.env`
and `certs/` archive first. Without the original encryption key and any
required legacy keys, encrypted mailbox credentials and OAuth tokens cannot be
recovered.

```bash
# Example for recovery to a confirmed empty, separate PostgreSQL 16 volume.
# Set backup to the saved directory path first.
(cd "$backup" && sha256sum -c checksums)
tar -xzf "$backup/config.tar.gz"
# A logical restore has a new system identifier. Preserve the old binding
# in the backup and set the extracted copy aside on the recovery host only.
if [ -d certs/database-state ]; then
  mv certs/database-state "$(mktemp -d ./restored-state.XXXXXXXX)/"
fi
export COMPOSE_FILE=docker-compose.yml:docker/compose.postgres16.yaml
INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=0 docker compose up -d --wait postgres
docker compose exec -T postgres pg_restore --single-transaction --exit-on-error --no-owner -U inboxbridge -d inboxbridge < "$backup/database.dump"
docker compose down
unset COMPOSE_FILE
# Start the standard migration from the restored 16 volume.
INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=1 docker compose up --build -d
```

These commands assume a separate Linux or macOS recovery project, no other overrides and a new, empty PostgreSQL 16 volume. For a backup taken
after the 18 cutover use a separate matching PostgreSQL 18 recovery server.
Preserve the cutover settings with that backup. If a database still exists,
stop the stack and investigate before overwriting it. Restoring an older dump
over a newer live schema can discard data. After recovery, confirm the expected InboxBridge version, users, source
accounts, and recent import history before allowing normal polling to resume.

## Release notices

Both sign-in pages and Preferences display the installed UI version offline.
Opening the **GitHub Releases** link visits GitHub in your browser. GitHub can
see the visitor's network address and may recognize their GitHub account.

Administrators can use **Preferences → Check for updates** for one server check,
or enable **Check daily for this installation**. The checkbox affects all
administrators and defaults to off. Changing the setting saves it immediately.
Turning it off stops future scheduled requests. A check already sent cannot be
withdrawn. The setting is stored in PostgreSQL and survives restarts and full
database restores.

The server contacts GitHub over HTTPS. GitHub sees the server's outbound IP,
a generic InboxBridge client name and request timing. The request excludes the
installed version, credentials, browser headers and instance identifiers. All
administrators share a 24-hour result, including for manual checks. A failure
shows **Unavailable** and delays the next eligible request by 15 minutes,
doubling up to six hours. Manual checks respect this delay. When enabled, the
scheduler checks eligibility every 15 minutes. A newer stable release produces
an administrator notification. No check downloads or installs a release.

## Upgrade An Existing Installation

Read the [upgrade checklist and PostgreSQL version guidance](UPGRADE.md)
before scheduling downtime. The release notes include this same checklist.

Every GitHub Release includes the versioned InboxBridge bundle, a SHA-256
checksum, and a direct link to this exact version of the guide. Upgrade in the
same deployment directory so Docker Compose keeps using the existing
PostgreSQL volume. Do not use `docker compose down -v`: that removes the data
volume rather than upgrading it. Keep the original Compose project name,
including any custom `-p` or `COMPOSE_PROJECT_NAME`. The standard stack
[upgrades the bundled 16 database to 18](#postgresql-16-to-18) automatically.
Read the storage requirements below before stopping the old stack.
Never change just the image tag.

After installing the new files, run `bash scripts/upgrade.sh` in the deployment
directory. Set `COMPOSE_PROJECT_NAME` if you previously passed a custom `-p`.
Compose rebuilds the two applications from those files. These commands do
not download a release. For prebuilt images, select the matching new backend
and frontend tags or digests and keep using the image override.

1. Record the version shown on the current InboxBridge sign-in screen or in Preferences and download the newer release bundle plus its `.sha256` file from [GitHub Releases](https://github.com/tdferreira/inboxbridge/releases).
2. Create and verify the paired database/configuration backup described in [Back Up And Recover Your Deployment](#back-up-and-recover-your-deployment).
3. Verify the release download from the directory containing both files, then stop the stack without deleting volumes:

   ```bash
   sha256sum -c inboxbridge-vX.Y.Z.sha256
   docker compose down --timeout 120
   ```

4. Extract the new bundle into the existing deployment directory. It deliberately does not include your `.env` or generated certificates, so those local files remain in place:

   ```bash
   unzip -o inboxbridge-vX.Y.Z.zip
   bash scripts/upgrade.sh
   ```

5. Open the admin UI and confirm that its displayed version is `X.Y.Z`. Docker Compose starts PostgreSQL first and InboxBridge applies its database migrations during startup; do not restore an older database schema over a successful newer migration. If the version does not change, confirm that the browser is not using a cached page and inspect `docker compose ps` / `docker compose logs inboxbridge inboxbridge-admin`.

Browser extensions are separate release artifacts. Upgrade an installed
extension from its browser store when available, or follow the extension
installation documentation in the release notes for manual installation.

**If startup reports missing or mismatched data, stop.** Check the original
project name, Docker context, volume, configuration and certificates. Never
delete volumes, remove identity files or disable checks to fix an upgrade.

- Released configurations without `INBOXBRIDGE_REQUIRE_EXISTING_DATABASE`
  default to `1`. A missing volume stops startup even if certificates are
  missing. Keep the original `.env` and encryption keys.
- The new installation template selects `auto`. Empty storage is accepted
  only if there is no previous CA signal or database identity. After setup
  you can set `1` for additional protection if moving the deployment.
  The 16 recovery override accepts `0` only for deliberate recovery.
  It cannot override a binding or initialize PostgreSQL 18.
- Existing clusters must have an InboxBridge user, Flyway history and import
  table. The first healthy startup records the PostgreSQL system identifier
  under `certs/database-state/`. Preserve this directory when rotating TLS
  certificates. Later starts reject a different identifier. Verify the volume
  on the first upgrade from a release without a recorded identifier.

An identifier cannot distinguish physical copies of one cluster or prove
that a snapshot contains the latest writes. Replacing both the configuration
and storage can look like a new installation. Test an off-host restore before
upgrading and retain the original installation until you verify the result.

## PostgreSQL 16 to 18

See [why PostgreSQL 18](UPGRADE.md#why-postgresql-18) for the support dates
and how hybrid TLS applies to the database connection.

Standard Compose migrates a stopped stock 16 cluster from `postgres_data`
(read-only, root or nested `pgdata`) to `postgres18_data` on first startup.
A network-isolated worker exports a private copy. The restore runs as a
single transaction. The target must match every public table's row count
and row digests, sequence state and role password verifier. The application
then applies pending schema migrations. Both volumes must remain available.
Keep backups off-host and plan for downtime and extra disk space. Confirm
you have the original volume and check user and import counts beforehand.

For a stopped installation with an interrupted PostgreSQL 16 primary, use
`bash scripts/upgrade.sh` (add `--no-build` for prebuilt images). It checks
the actual Docker mounts on the host. A stale PID file alone cannot prove
that a server is offline. Keep the old server, automatic restarts and
other users of the volume stopped throughout the upgrade. These checks
cannot exclude writers outside Docker or prevent another administrator
from starting a server. Use only a standard local named volume.

The worker compares the files including WAL, removes the stale PID file
only on the disposable copy, lets PostgreSQL 16 recover and stops it cleanly.
If recovery fails, preserve the original and consult the logs. Never remove
the original PID file, use pg_resetwal or delete an incomplete target.
Plain Compose keeps its clean-shutdown requirement for the initial transfer.

After the upgrade, inspect the result
before resuming polling or accepting writes.

```bash
docker compose ps -a
docker compose logs postgres-export postgres-restore
docker compose exec -T postgres psql -U inboxbridge -d inboxbridge -c \
  'SELECT version(), (SELECT count(*) FROM app_user), (SELECT count(*) FROM imported_message)'
```

Check recent imports, mailbox settings, encryption keys and logins. A missing
active destination, partial copy, changed original or identity mismatch
blocks startup. Stop and retain both volumes, including any partial data.
Check free space, logs and original project identity. Never discard an
unverified target to retry automatically. Keep writes frozen while recovering.
If needed, use the 16 override below to inspect the intact original before any
new writes. A later retry after returning to 16 requires a new verified copy.

Custom databases, additional roles, external tablespaces, bind mounts,
replicas and external PostgreSQL require a separate administrator-led plan.

### Optional manual transfer to an external volume

To defer automatic migration on a confirmed original installation, select
`COMPOSE_FILE=docker-compose.yml:docker/compose.postgres16.yaml` in the
deployment environment on Linux or macOS before starting the new release.
Preserve existing application overrides and put the 16 file last. Start
the application on 16 once to record its identity, then follow these steps
only if you want to manage a separate external volume.

1. Rehearse on isolated copies first. Confirm Docker Compose supports
   [volume replacement](https://docs.docker.com/reference/compose-file/merge/#replace-value).
   Allow space for the original, a temporary physical copy, a logical dump,
   the destination and working space. Stop all writers. Make the paired
   backup above, copy it off-host and test restoring it. Do not rely on an
   archive listing or a checksum alone.
2. While the original database is still running, record its actual volume
   name. Check that the name belongs to this deployment. Keep the original
   project directory and encryption configuration. Disable automatic stack
   updates and ensure the old server stays offline throughout the move.

   ```bash
   old_volume=$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/var/lib/postgresql/data"}}{{.Name}}{{end}}{{end}}' "$(docker compose ps -q postgres)")
   echo "$old_volume"
   docker compose exec -T postgres psql -U inboxbridge -d inboxbridge -c \
     'SELECT version(), (SELECT count(*) FROM app_user), (SELECT count(*) FROM imported_message)'
   docker compose down --timeout 120
   bash scripts/upgrade-postgres18.sh --copy-stopped-volume "$old_volume"
   ```

3. Wait for success. The helper works from a read-only source mount, runs
   both workers without networking and restores in one transaction on a new
   volume. It compares all public table counts and row digests, sequence
   values and the stored role password verifier. A partial target cannot pass
   the startup check. Failed copies may contain sensitive data. Secure them
   and investigate before retrying. Each retry creates another destination.
4. Only after verification, save the printed `INBOXBRIDGE_POSTGRES18_VOLUME`
   setting in your deployment's `.env`. Also set
   `COMPOSE_FILE=docker-compose.yml:docker/compose.postgres18.yaml` on Linux
   or macOS. Remove the 16 override. Keep existing application overrides and append
   the PostgreSQL file last. Explicit `-f` arguments override this list, so
   include the same file last in those commands. Keep the new settings for
   future releases. The selected volume is external and must already exist.
5. Keep polling and other delivery paths disabled during validation. Set
   `POLL_ENABLED=false` and check for persisted polling overrides. Isolate
   outbound mail access if necessary. Start PostgreSQL alone and compare
   counts with the source inventory before admitting any clients.

   ```bash
   docker compose up -d --wait postgres
   docker compose exec -T postgres psql -U inboxbridge -d inboxbridge -c \
     'SELECT version(), (SELECT count(*) FROM app_user), (SELECT count(*) FROM imported_message)'
   docker compose up -d --build
   ```

6. Verify existing logins, mailbox settings, decryption, migration history,
   import checkpoints and recent runs. Recreate the containers once and check
   persistence again. Resume polling only after acceptance. Take a new paired
   backup and retain the original volume and pre-upgrade backup.

**Rollback before accepting writes** requires a deliberate release of the 18
binding. Stop the new stack without deleting volumes. Preserve
`certs/database-state/16` and move only `certs/database-state/18`, if present,
to a secure rollback archive outside the state directory. Select the 16 override above
and remove any explicit 18 override and external volume setting. Start the same application
release on 16 in its original project with
`INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=1`. After new writes or mail delivery,
freeze both sides and reconcile changes first. Returning to a stale database
can lose new records or repeat deliveries. Never prune the rollback volume.

## Secret Rotation Safety

Secret rotation is now intentionally high-friction:

1. Configure the new active key or secret provider.
2. Keep all legacy decrypting keys available.
3. Open `Administration -> Secret management`.
4. Start `Re-encrypt stored secrets`.
5. Review the backend-verified prerequisites shown in the dialog.
6. If the cooldown is enabled, wait until the scheduled execution time.
7. After completion, save the verification details shown in the dialog before
   retiring any legacy keys.

The dialog now validates actual backend readiness, not just operator
acknowledgements. It also returns post-run verification messages and a list of
items the operator should save in recovery notes, such as the active key id
and any still-required legacy keys.

Important host/access notes:

- if you want to sign in from another device such as a phone, tablet, or another laptop, prefer a hostname covered by the generated or custom certificate
- passkeys/WebAuthn do not work reliably on raw IP hosts such as `https://192.0.2.10:3000`
- the `/remote` PWA install prompt also depends on the browser treating the HTTPS origin as trusted
- browser geolocation prompts can fail or behave inconsistently on self-signed or otherwise untrusted HTTPS origins

### Browser geolocation

If **Share Device Location** fails on trusted HTTPS, inspect the document
response for `/` or `/remote` in the browser's Network panel. Both bundled
ingress modes send `Permissions-Policy: camera=(), geolocation=(self), microphone=()`.
An external proxy that replaces this header with `geolocation=()` prevents the
browser from asking for consent. Preserve the document policy through the proxy.
Where supported, `document.featurePolicy.allowsFeature('geolocation')` checks the
policy without requesting a position. A true result still leaves the decision
to the browser, OS and user.

After changing the server or proxy policy, reload the page to receive the new
document headers. If you declined a browser prompt and want to try again, reset
location access to **Ask** for this site, then choose **Security → Sessions →
Capture Now**. Resetting site permissions alone cannot change a document policy.

Check **Security → Sessions** for the capture time and device coordinates.
Displaying the list makes no external location request. **Open in Google Maps**
asks before each navigation. Confirming shares the displayed coordinate pair
and the browser's network address with Google. The link opens without a referrer
or access to the originating window. Google may also recognize an existing login.
Device capture, Google Maps and approximate Geo-IP are separate choices.

To offer optional **Resolve places**, supply a [BigDataCloud server API key](https://www.bigdatacloud.com/docs/reverse-geocoding/reverse-geocode-to-city-api)
as `BIGDATACLOUD_API_KEY` in the backend process environment and recreate the
backend. Use a protected secret injector or a backend-only Compose override.
Leave the variable unset to disable this feature. Use the [server API for stored
coordinates](https://www.bigdatacloud.com/docs/article/why-is-reverse-geocoding-api-free)
and review provider terms, quotas and data processing before enabling it.

Each confirmation covers the missing areas from active sessions and recent
logins shown at that moment.
InboxBridge rounds coordinates to 0.1° (about 11 km of latitude), combines
duplicates and queries the provider sequentially. Results marked ≈ can identify
the wrong town. Approximate locations are still sensitive. The provider can link
the areas by time, server IP and API account. A home server may share the
browser's public IP. No username, session ID, device IP field or accuracy is sent.
Closing the view or cancelling stops remaining requests. Sent requests cannot
be withdrawn. A busy server, the local limit of 30 requests per minute per
instance or a provider failure stops the queue.

InboxBridge [can reuse BigDataCloud results](https://www.bigdatacloud.com/reverse-geocoding).
It stores the account ID, rounded coordinate pair, approximate place name and
expiry in PostgreSQL for 365 days. These records are part of database backups.
Saved labels appear next to matching coordinates on later visits. The button
appears only when an area needs a lookup. Expired labels require a new
confirmation. Reads never extend the lifetime. An hourly job removes expired
entries from both location caches, even if lookups are disabled. Deleting the
account also removes its rounded place records.

Geo-IP is off by default. When enabled, new IP lookups use a separate 90-day
cache. Existing entries keep their original expiry. Set **Administration →
Authentication Security → Geo-IP cache lifetime** or
`SECURITY_AUTH_GEO_IP_CACHE_TTL` to override the default. Shorter periods
can improve sign-in warnings when addresses are reassigned. Cache expiry
does not remove the original session history.

If you already have your own certificates, replace:

- `certs/backend.crt` and `certs/backend.key` for the backend
- `certs/frontend.crt` and `certs/frontend.key` for the admin UI
- `certs/ca.crt` too if the frontend proxy must trust a private CA

For Let's Encrypt, the usual mapping is:

- `fullchain.pem` -> `*.crt`
- `privkey.pem` -> `*.key`

Bootstrap admin credentials:

- username: `admin`
- password: `nimda`

The login screen only prefills those bootstrap credentials while the original bootstrap admin is still untouched and still required to change that default password. Once the password changes or a passkey is added, the UI stops prefilling them.

The `Security -> Sessions` view now shows:

- normal browser sessions and `/remote` sessions together
- best-effort browser/device labels
- approximate Geo-IP location when configured
- optional device-reported location captured from the browser, including an `Open in Google Maps` confirmation when coordinates are available

## Google Cloud Setup For Gmail API

If you want InboxBridge to use the Gmail API, you must first register this application in Google Cloud.

InboxBridge normally uses one shared Google Cloud OAuth client for the whole deployment when Gmail is the destination provider.

That means:

- you do not need one Google Cloud project per Gmail user
- each user still performs their own Gmail OAuth consent
- each user gets their own Gmail refresh token

Create the Google Cloud side like this:

1. Open [Google Cloud project creation](https://console.cloud.google.com/projectcreate) and create or choose a project.
2. Open the [Gmail API library page](https://console.cloud.google.com/apis/library/gmail.googleapis.com) and enable the Gmail API for that project.
3. Open [Google Auth Platform branding](https://console.cloud.google.com/auth/branding) and fill in the app name, support email, and developer contact details.
4. Open [Google Auth Platform audience](https://console.cloud.google.com/auth/audience), keep the app in testing while you are setting up, and add the Gmail accounts that should be allowed to consent as test users.
5. Open [Google Auth Platform clients](https://console.cloud.google.com/auth/clients), create an OAuth client, and choose `Web application`.
6. Add this authorized redirect URI:

```text
https://localhost:3000/api/google-oauth/callback
```

Or, for a real deployment:

```text
https://<your-domain>/api/google-oauth/callback
```

7. Copy the generated `Client ID` and newly visible `Client secret`.
8. Paste them into `Administration -> OAuth Apps -> Google OAuth`, or fill
   these deployment-level values in `.env` if you intentionally manage shared
   OAuth app settings there:

```dotenv
GOOGLE_CLIENT_ID=replace-me
GOOGLE_CLIENT_SECRET=replace-me
GOOGLE_REDIRECT_URI=https://localhost:3000/api/google-oauth/callback
```

Notes:

- `GOOGLE_REFRESH_TOKEN` is optional in multi-user mode.
- Most users should connect their Gmail account from the admin UI instead of placing a Gmail refresh token in `.env`.
- `GMAIL_DESTINATION_USER` should usually stay `me`.
- the destination Gmail flow asks only for the Gmail import/label scopes it actually needs; reading Gmail mailboxes through OAuth applies only to source email accounts that explicitly use Google OAuth

Official Google references:

- [Create access credentials](https://developers.google.com/workspace/guides/create-credentials)
- [Using OAuth 2.0 for web server applications](https://developers.google.com/identity/protocols/oauth2/web-server)
- [Manage OAuth clients](https://support.google.com/cloud/answer/15549257)

## Config-file-only IMAP source recipe

The admin UI is the recommended setup path because it can encrypt UI-managed
mailbox passwords and OAuth refresh tokens. For a personal deployment where you
prefer one auditable config file and accept plaintext operator-managed mailbox
secrets, define an env-managed source in `.env`:

```dotenv
MAIL_ACCOUNT_0__ID=outlook-main
MAIL_ACCOUNT_0__ENABLED=true
MAIL_ACCOUNT_0__PROTOCOL=IMAP
MAIL_ACCOUNT_0__HOST=outlook.office365.com
MAIL_ACCOUNT_0__PORT=993
MAIL_ACCOUNT_0__TLS=true
MAIL_ACCOUNT_0__AUTH_METHOD=PASSWORD
MAIL_ACCOUNT_0__OAUTH_PROVIDER=NONE
MAIL_ACCOUNT_0__USERNAME=person@example.com
MAIL_ACCOUNT_0__PASSWORD=replace-me-app-password
MAIL_ACCOUNT_0__FOLDER=INBOX,Archive
MAIL_ACCOUNT_0__FETCH_MODE=IDLE
MAIL_ACCOUNT_0__CUSTOM_LABEL=Imported/Outlook
MAIL_ACCOUNT_0__FOLDER_LABEL_MAPPINGS=INBOX=Imported/Inbox;Archive=Imported/Archive
MAIL_ACCOUNT_0__SPAM_JUNK_STRATEGY=IMPORT_AND_ROUTE
MAIL_ACCOUNT_0__SPAM_JUNK_SOURCE_FOLDERS=Spam,Junk
```

`MAIL_ACCOUNT_0__CUSTOM_LABEL` is the default Gmail label for that source.
`MAIL_ACCOUNT_0__FOLDER_LABEL_MAPPINGS` is optional and only affects Gmail API
destinations. Use `folder=Gmail/Label` entries separated by semicolons; the
folder side is matched against the actual source IMAP folder of each imported
message.
`MAIL_ACCOUNT_0__SPAM_JUNK_STRATEGY` is optional. The default `IGNORE` leaves
spam/junk folders alone. `IMPORT_NORMAL` imports the configured
`MAIL_ACCOUNT_0__SPAM_JUNK_SOURCE_FOLDERS` as normal mail. `IMPORT_AND_ROUTE`
imports those folders and routes Gmail destinations to `SPAM`; IMAP
destinations append those messages to the destination spam/junk folder
configured in the UI. The older singular
`MAIL_ACCOUNT_0__SPAM_JUNK_SOURCE_FOLDER` remains supported for one-folder
configs.

## Configuration Backups

InboxBridge has two admin-only backup export tiers.

Use the safe tier for reviews, support handoff, and change tracking:

The endpoint is intended for an authenticated admin session. If you call it
with `curl`, include the session cookie from an active admin login.

```bash
curl --cacert certs/ca.crt https://localhost:3000/api/admin/config-backups/safe
```

That response redacts mailbox passwords, OAuth refresh tokens, client secrets,
and other secret material. It is useful for understanding what is configured,
but it cannot restore mailbox access by itself.

Use the encrypted secret tier only for controlled recovery storage. It requires:

- an authenticated admin browser session
- fresh passkey or password reauthentication through the existing secret-management step-up flow
- explicit acknowledgement that the export grants mailbox access to anyone who can decrypt it
- an operator-owned ML-KEM-768 public key in X.509 SubjectPublicKeyInfo PEM format

On a trusted offline machine with OpenSSL 3.5 or later, generate a fresh key
pair in a private directory. Use new file names to avoid replacing an existing
recovery key.

```bash
umask 077
openssl genpkey -algorithm ML-KEM-768 -out backup-key.pem
openssl pkey -in backup-key.pem -pubout -out backup-public.pem
```

Keep `backup-key.pem` offline and separate from the backup. Send only the
contents of `backup-public.pem` as `publicKeyPem`, with `riskAcknowledged`
set to `true`, in the authenticated JSON POST to
`/api/admin/config-backups/encrypted-secrets`. Omit `keyAlgorithm` or set it
to `ML-KEM-768`. Save the entire response as `backup.json`. The server
returns a version 2 ML-KEM-768 and AES-256-GCM envelope. It stores only audit
metadata including the public-key fingerprint.

**Existing RSA clients** must now set `"keyAlgorithm": "RSA-OAEP-SHA256"`
explicitly and supply an RSA key of at least 3072 bits for new version 1
exports. These use classical key wrapping. Previously exported RSA backups
remain readable.

Recover either format offline with Node 26 LTS, using a new output file on
a protected volume. The recovery script verifies the recipient and authenticates
the entire backup before creating the file with owner-only permissions.
Run it as an unprivileged user on Linux or macOS in a private offline
directory containing the backup and a temporary copy of the key. Use plain
filenames in that directory. The CLI rejects paths and symbolic links and
requires support for `O_NOFOLLOW`. Keep the original key separate and remove
the temporary copy after recovery.

```bash
node /path/to/inboxbridge/scripts/backup/decrypt-config-backup.mjs backup.json backup-key.pem recovered.json
```

The recovered JSON contains the configuration in plaintext. Recovery does
not import it into a running instance or change your database encryption key.

Treat the decrypted file like mailbox credentials. Store it offline, restrict
access tightly, and rotate mailbox passwords or OAuth grants if it is exposed.

## Microsoft Setup For Outlook Source And Destination Accounts

If you want InboxBridge to fetch Outlook accounts with OAuth2, or to append imports into an Outlook destination mailbox with Microsoft OAuth2, you must first register this application in Microsoft Entra.

Typical flow:

1. Create or use a Microsoft Entra / Azure account.
2. Register an application.
3. Choose the correct supported account type.
4. Add the web redirect URI:

```text
https://localhost:3000/api/microsoft-oauth/callback
```

5. Create a client secret.
6. Grant the required mailbox OAuth permissions.

Typical `.env` values:

```dotenv
MICROSOFT_TENANT=consumers
MICROSOFT_CLIENT_ID=replace-me
MICROSOFT_CLIENT_SECRET=replace-me
MICROSOFT_REDIRECT_URI=https://localhost:3000/api/microsoft-oauth/callback
```

Notes:

- `consumers` is usually right for Outlook.com / Hotmail / Live accounts.
- one Microsoft app can usually be reused across many personal mailboxes and Outlook destination mailboxes
- each mailbox still grants its own consent
- `SECURITY_TOKEN_ENCRYPTION_KEY` must already be configured before the browser callback route can exchange Google or Microsoft OAuth authorization codes securely
- the Microsoft frontend callback route now surfaces the backend's structured exchange errors directly and returns to InboxBridge automatically after a successful in-browser exchange

## Registration CAPTCHA And Authentication Security

InboxBridge now protects self-registration with a real CAPTCHA flow instead of
the older arithmetic challenge.

Current providers:

- `ALTCHA`: default, self-hosted, privacy-friendlier, no external registration or token; InboxBridge now uses ALTCHA's v2 signed proof-of-work challenge format and defaults the browser-side cost to a lighter `250` so the custom registration-modal solver stays responsive
- `TURNSTILE`: optional Cloudflare Turnstile provider
- `HCAPTCHA`: optional hCaptcha provider

Recommended operator path:

- leave the default `ALTCHA` provider in place for a new deployment
- the bundled content security policy blocks the external scripts for `TURNSTILE` and `HCAPTCHA`. Keep `ALTCHA` selected with the stock ingress. Provider credentials alone cannot enable those widgets.
- configure and override those settings from `Administration -> Authentication Security`

That same admin section also controls:

- login lockout thresholds and durations
- registration challenge TTL
- the backend registration lockout, which reuses the same per-client-IP threshold and exponential block timings as login attempts
- Geo-IP provider order and timing
- provider-specific credentials such as Turnstile, hCaptcha, and optional IPinfo Lite secrets
- new-session notifications that now differentiate `Admin UI` vs `Remote control` sign-ins and can include approximate location details when available

On the admin UI itself, the unauthenticated login and registration forms also
apply a short client-side submit cooldown after each attempt so repeated button
presses do not rapidly hammer the backend between those server-side lockout
windows.

## Destination Mailbox Options

Users now configure the destination mailbox from `My Destination Mailbox` in the admin UI.

Available choices:

- `Gmail`: Gmail API import with Google OAuth
- `Outlook`: IMAP APPEND with Microsoft OAuth2 only; the UI keeps the Outlook IMAP/XOAUTH2 settings fixed and only asks for the destination folder plus the Microsoft account connection
- `Yahoo Mail`: IMAP APPEND with password or app password
- `Proton Mail Bridge`: IMAP APPEND against the local Proton Bridge endpoint
- `Generic IMAP`: manual IMAP APPEND settings

Rules enforced by the app:

- InboxBridge now requires TLS for every source and destination mailbox connection; insecure IMAP/POP3 mailbox settings are rejected instead of being saved
- a source mailbox cannot be the same mailbox as `My Destination Mailbox`
- if changing the destination would make an existing source point to the same mailbox, InboxBridge disables that source automatically until the conflict is resolved
- InboxBridge also treats cross-user mailbox mixing as a hard privacy boundary: polling is expected to keep every source tied to its owning destination mailbox, and the backend regression suite now includes multi-user GreenMail isolation coverage for that rule
- Gmail destinations are only considered ready after `Save and Authenticate` finishes successfully
- Outlook destinations can save folder-only edits without reconnecting, but changes that affect the connected mailbox identity still require Microsoft OAuth again
- new Outlook source accounts rely on `Save and Connect Microsoft`; the plain `Add` action is hidden until the account is no longer in the first-link flow
- editing an existing source account keeps its provider preset fixed and only shows provider-specific fields such as `Folder` or `Custom Label` when that provider supports them

After the destination mailbox and at least one personal source email account are configured, the user can also use the lightweight `/remote` page to trigger polling without opening the full admin workspace. That page now also mirrors the live polling progress model, so it can show the currently running source during a batch poll and expose pause/resume/stop plus per-source `Move Next` / `Retry` controls when the signed-in remote viewer is allowed to manage that run. Pause/stop requests are now honored during the current source too, because the backend checks the live-control state between fetched messages instead of waiting for the entire source to finish.

## Single-User vs Multi-User

Use:

```dotenv
MULTI_USER_ENABLED=true
```

for the normal multi-user mode.

Use:

```dotenv
MULTI_USER_ENABLED=false
```

if you want only the bootstrap admin and do not need user registration or user management.

## Adding Source Email Accounts

You can define source email accounts in two ways:

- in `.env` using `MAIL_ACCOUNT_<n>__...`
- in the admin UI

For stronger secret management, deployments can disable env-managed mailbox
secrets entirely with:

```dotenv
SECURITY_ALLOW_ENV_MANAGED_MAILBOX_SECRETS=false
```

When that policy is disabled, InboxBridge ignores `MAIL_ACCOUNT_*` source
definitions and the shared `GMAIL_REFRESH_TOKEN` fallback from `.env`. Generic
bootstrap settings such as database, public URL, TLS, and scheduler defaults
still remain in `.env`.

For stronger deployment-level secret custody and rotation planning after
bootstrap, use `Administration -> Authentication Security -> Secret management`
in the admin UI. That area shows provider health, migration targets for
`LOCAL`, `OPENBAO_TRANSIT`, `VAULT_TRANSIT`, and `SPLIT_KEY`, plus guided
re-encryption and recovery workflows.

Example env-managed source:

```dotenv
MAIL_ACCOUNT_0__ID=outlook-main
MAIL_ACCOUNT_0__ENABLED=true
MAIL_ACCOUNT_0__PROTOCOL=IMAP
MAIL_ACCOUNT_0__HOST=outlook.office365.com
MAIL_ACCOUNT_0__PORT=993
MAIL_ACCOUNT_0__TLS=true
MAIL_ACCOUNT_0__AUTH_METHOD=OAUTH2
MAIL_ACCOUNT_0__OAUTH_PROVIDER=MICROSOFT
MAIL_ACCOUNT_0__USERNAME=replace-me@example.com
MAIL_ACCOUNT_0__FOLDER=INBOX
MAIL_ACCOUNT_0__FETCH_MODE=POLLING
MAIL_ACCOUNT_0__CUSTOM_LABEL=Imported/Outlook
```

If no `MAIL_ACCOUNT_*` values are configured, InboxBridge loads no env-managed source accounts.
If `SECURITY_ALLOW_ENV_MANAGED_MAILBOX_SECRETS=false`, InboxBridge also ignores
configured `MAIL_ACCOUNT_*` values even if they are present.

IMAP sources can now also choose a fetch mode:

- `POLLING`: normal scheduled fetches using the effective poll interval and fetch window
- `IDLE`: a long-lived IMAP IDLE watcher per selected folder, renewed periodically, with independent scheduled safety polling enabled by default; notification-only mode can be restored explicitly, retaining disconnected-watcher fallback

`IDLE` is only available for IMAP accounts. POP3 sources are always forced back to `POLLING`. Saving a source after switching it to `IDLE` refreshes the watcher registry immediately, so the new watcher starts right away instead of waiting for the periodic refresh loop.

For UI-managed IMAP source accounts, the admin UI can also store optional post-poll source-side actions:

- leave handled mail untouched
- mark handled mail as read
- mark handled mail as forwarded
- delete handled mail
- move handled mail into another source folder

Those actions run after either a successful import or a duplicate match. POP3 accounts do not expose them because the protocol does not support equivalent source-side folder or flag operations. The forwarded option sets the IMAP `$Forwarded` flag when the source server supports it.

## Recommended First Run

1. Boot the stack.
2. Sign in as `admin`.
3. Change the bootstrap password.
4. Connect the destination mailbox from the admin UI.
5. Add one source email account.
6. Complete provider OAuth if needed.
7. Run a manual poll.
8. Optionally open `https://localhost:3000/remote` after setup if you want the lightweight remote-control page on phones or quick-access devices.

Once signed in, users can optionally:

- install `/remote` as a PWA shortcut on supported devices
- share the current session's device location from either the main app or `/remote`
- verify recent sign-ins, device/browser labels, and session types from `Security -> Sessions`
- control an active poll from the live progress panel in `My Poller Settings` or `Global Poller Settings`, including pause/resume/stop plus per-source `Move Next` / `Retry` actions when the current viewer is allowed to manage that run

## Related Docs

- [`README.md`](../README.md)
- [`OAUTH_SETUP.md`](OAUTH_SETUP.md)


## Resilient IMAP IDLE

IDLE sources use distinct controls for connection renewal and stale-connection
recovery. A successful renewal updates an acknowledgement timestamp; it does
not fetch messages and does not create an import execution.

| Environment default | Value | Meaning |
| --- | --- | --- |
| `MAIL_IDLE_RENEWAL_INTERVAL` | `PT25M` | Renew each folder's IDLE command through DONE/NOOP. |
| `MAIL_IDLE_RENEWAL_TIMEOUT` | `PT20S` | Bound the response wait; failure reconnects the watcher. |
| `MAIL_IDLE_SAFETY_POLL_INTERVAL` | `PT30M` | Poll only after this duration without an acknowledged renewal or successful mailbox sync. |
| `MAIL_IDLE_SAFETY_POLLING_ENABLED` | `true` | Enable the stale-acknowledgement safety policy. |

Administration → Global Polling Settings exposes inherited/explicit values.
Each IDLE source's polling dialog can override its renewal interval, safety
policy and safety deadline, or leave fields blank to inherit. The response
wait stays global. Values persist in PostgreSQL; V74 and V75 add nullable
settings columns without changing mailbox credentials or checkpoints.

The safety deadline must exceed the effective renewal interval **plus** its
response wait. Renewal interval plus response wait must remain below 29 minutes.
The API validates global and mailbox overrides together; an admin change cannot
invalidate an existing mailbox override. For example, renewal `10m`, response
wait `20s` and safety `15m` are valid. Ordinary polling intervals continue to
control POLLING sources; they no longer set the IDLE safety deadline.

After commit, only watchers with changed renewal timings reconnect. Policy or
safety-deadline changes leave connections intact. Each folder is tracked:
the oldest acknowledgement prevents one healthy folder hiding a stalled sibling.
A successful safety sync advances the deadline, avoiding a poll on every scheduler
tick after a connection becomes stale. Enablement, cooldown, throttling and the
shared per-source execution guard still apply. If the new policy is explicitly
disabled, the legacy detected-disconnection fallback retains its two-minute
threshold and ordinary polling interval.

After an authentication refusal, InboxBridge allows one retry after a minute,
then waits 30 minutes and doubles the delay up to six hours. Rate limits use
15 minutes to four hours. The pause applies across folders and polls for
the same account. Update saved credentials if they have changed.

InboxBridge leaves unreadable messages on the original server. Check the
source and use its individual poll action to retry pending messages after
fixing the underlying issue. Provider cooldowns still apply. Messages over 32 MiB require separate handling.

Notifications trigger `idle-source` imports. Startup/reconnection queues a catch-up
with trigger `idle-catchup`, counted separately. Successful renewals only update
health diagnostics. Historical `idle-source` events from older versions cannot
be reliably split after the fact and are not rewritten.

A valid connection acknowledgement does not prove that every mailbox notification
was delivered. This policy supervises connection health; it intentionally does
not perform unconditional periodic mailbox scans. GreenMail covers protocol,
recovery and counter behavior with synthetic mail; real-provider longevity still
requires operator testing. Pass environment defaults into the backend service,
not merely unused Portainer variables. After upgrading an earlier experimental
build, set `15m` in the **new safety deadline field** if that is your desired
fallback delay; the ordinary polling interval is a separate setting.

## Prebuilt images

[Container setup and release publication](CONTAINERS.md) ([Français](CONTAINERS.fr.md))
explains the image-only Compose override, version matching, certificate
requirements and independent fork publication. The same image pair supports
standard internal TLS by default, or an existing HTTP deployment behind a trusted
external HTTPS terminator with frontend TLS_ENABLED=false. Keep the backend's
explicit HTTP settings and private/loopback ingress in the latter profile.

IDLE production timing limits are shared by environment defaults, inherited
settings and API overrides: renewal is at least one minute, renewal plus the
response deadline stays below 29 minutes, and safety is at most 24 hours and
strictly exceeds that renewal window. Invalid API values return a client error
before persistence. Invalid legacy per-source values are isolated so they cannot
abort another user's scheduler batch. State snapshots are read in short
transactions that finish before mailbox I/O. Accelerated protocol timing uses
a test-only execution seam, never a production configuration bypass.

## TLS connection warnings

The web app, InboxBridge Go and extension popup warn when the HTTPS endpoint
reports classical key exchange. The connection is still encrypted. Someone
who records the traffic could potentially decrypt it later if the classical
key exchange becomes breakable. Update the browser and OS, then check whether
a corporate proxy or your HTTPS terminator supports hybrid TLS 1.3. Keep
certificate and hostname verification enabled.

The bundled Nginx endpoint reports the negotiated group category in the
`X-InboxBridge-Key-Exchange` response header. You can inspect it on an API
response in the browser's network panel. No warning does not prove hybrid TLS.
The indicator covers a single HTTPS hop. It says nothing about mail servers,
database connections or certificate signature algorithms.

If a proxy terminates public TLS, remove any upstream copy of the header.
Set it from the public connection's negotiated key exchange only. Use
`classical` for known classical exchanges, `hybrid` for hybrid ML-KEM and
omit the header if unknown. Never echo a client-supplied value or cache
another client's result. The HTTP-only frontend behind a proxy emits no
indicator itself. A TLS pass-through proxy needs no changes.
