# InboxBridge

[![Build](https://github.com/tdferreira/inboxbridge/actions/workflows/build.yml/badge.svg?branch=main)](https://github.com/tdferreira/inboxbridge/actions/workflows/build.yml)
[![License](https://img.shields.io/badge/license-Apache%202.0-2ea44f)](LICENSE)
[![Release](https://img.shields.io/badge/release-see%20tags-1f6feb)](https://github.com/tdferreira/inboxbridge/tags)
![Self-hosted](https://img.shields.io/badge/deployment-self--hosted-2ea44f)
![Stack](https://img.shields.io/badge/stack-Quarkus%20%2B%20React%20%2B%20PostgreSQL-1f6feb)
![AI-assisted](https://img.shields.io/badge/built%20with-AI--assisted-8A2BE2)

InboxBridge is a self-hosted mail importer. It connects to one or more source mailboxes, reads their messages, and imports those messages into one destination mailbox so you can keep a "one inbox, many accounts" workflow without relying on email forwarding.

It is designed for people who want to keep mail from several accounts together in one place while still controlling where credentials, tokens, and imported-message history are stored.

Explore the public project page: [https://tdferreira.github.io/inboxbridge/](https://tdferreira.github.io/inboxbridge/)

The site offers the same 28 locales as the admin UI. It includes a
[local Docker quick start](docs/CONTAINERS.md#local-quick-start) for a new
installation without an `.env` file, plus a generator for manual configuration.

## What InboxBridge Does

InboxBridge can:

- read mail from IMAP and POP3 source accounts
- import mail into Gmail through the Gmail API
- append mail into IMAP destination mailboxes such as Outlook and other providers
- manage source accounts either from `.env` or through the web interface
- store UI-managed secrets and OAuth tokens encrypted in PostgreSQL
- support multi-user or single-user deployments
- provide a full admin UI, a lightweight `/remote` control page, and browser extensions for quick poll status and control
- show live polling progress with pause, resume, stop, retry, and queue reprioritization controls
- let IMAP sources opt into real-time IMAP IDLE watching with durable UID checkpoints, periodic command renewal and safety polling when acknowledgements become stale
- keep durable POP3 UIDL checkpoints so scheduled polling can resume from newer POP mail instead of always re-reading only the latest tail window

## Who It Is For

InboxBridge is a good fit if you:

- want a self-hosted alternative to mailbox forwarding rules
- want to import mail from older or secondary accounts into one main mailbox
- need one deployment that can serve one person or several users
- are comfortable running Docker-based applications, even if you are not a developer

## Supported Mailbox Flows

Source mailboxes:

- IMAP with password/app password
- POP3 with password/app password
- Microsoft OAuth2 for Outlook / Hotmail / Live source accounts
- Google OAuth for supported Google-based source flows

Destination mailboxes:

- Gmail through the Gmail API
- Outlook.com / Hotmail / Live through IMAP APPEND with Microsoft OAuth2
- Yahoo Mail through IMAP APPEND
- Proton Mail Bridge through IMAP APPEND
- Generic IMAP APPEND destinations

## How It Works

InboxBridge includes:

- a Quarkus backend
- a React admin UI
- PostgreSQL for durable storage
- Docker Compose services for the backend, frontend, database, and local TLS certificate bootstrap

By default, the local Docker setup serves the app over HTTPS with generated self-signed certificates.

Published releases also provide prebuilt backend/frontend images for amd64 and arm64.
The same pair supports internal TLS by default or HTTP behind a trusted external
HTTPS terminator with frontend `TLS_ENABLED=false`.
See [prebuilt container setup](docs/CONTAINERS.md) ([Français](docs/CONTAINERS.fr.md))
to deploy without compiling, including from an independently maintained fork.

## Main Features

- Unified source account list in the UI, including read-only `.env` accounts and user-managed accounts
- Per-user destination mailbox configuration
- [Import deduplication](docs/ARCHITECTURE.md#dedupe-strategy) in PostgreSQL using
  source mailbox identifiers and exact message bytes. Distinct messages can
  share a `Message-ID`.
- WebAuthn passkey support for sign-in
- User sessions with browser/device hints, Geo-IP, and optional browser-reported device location
- Per-user notification history that survives refreshes and sign-in cycles
- Optional post-poll actions for IMAP sources such as mark as read, mark as forwarded, delete, or move to folder
- Per-source IMAP fetch mode: scheduled polling or real-time IMAP IDLE across one or more configured folders
- Optional per-folder Gmail label mappings such as `INBOX=Imported/Inbox;Junk=SPAM`
- Gmail invalid-attachment recovery for unsigned mail: when policy 6590 rejects
  a message, InboxBridge can remove directly prohibited attachments or supported
  ZIP/TAR/compressed archives containing them, add a visible removal notice, and
  retry once. DKIM/ARC, S/MIME, and PGP/MIME protected messages are never
  rewritten.
- Two-tier admin configuration backups: redacted review snapshots and public-key-encrypted secret exports
- Live polling over authenticated SSE with bounded parallel workers
- A mobile-friendly `/remote` page for quick poll control without opening the full workspace
- Chromium and Firefox extensions for toolbar status, manual polling, live activity indicators, and optional notifications

## What It Does Not Aim To Be

InboxBridge currently does not:

- encrypt secrets that you place directly in `.env`
- support every provider-specific OAuth flow
- include production-grade metrics, circuit breakers, or external secret-vault integration

## Quick Start

### Gmailify-style path in about 15 minutes

If your goal is simply “read one source mailbox and import it into Gmail,” use
this path first:

1. Copy `.env.example` to `.env`, generate `SECURITY_TOKEN_ENCRYPTION_KEY`,
   and start Docker Compose.
2. Open `https://localhost:3000` and sign in as `admin` / `nimda`.
3. Change the bootstrap password.
4. Create a Google Cloud OAuth web client using the direct checklist in
   [Google Cloud Setup For Gmail API](docs/SETUP.md#google-cloud-setup-for-gmail-api).
5. Paste the Google client ID and secret into `Administration -> OAuth Apps`.
6. Open `My Destination Mailbox`, connect Gmail, and complete Google consent.
7. Open `My Source Email Accounts`, add your IMAP source, choose folders, and
   optionally add Gmail labels or per-folder label mappings.
8. Run a poll and confirm the imported mail appears in Gmail.

That route keeps `.env` small and stores UI-managed mailbox secrets encrypted.
If you prefer a config-file-only deployment, see
[Config-file-only source setup](#config-file-only-source-setup).

### 1. Prepare the environment

For a new installation only, copy the example configuration file.
If upgrading, [keep your existing settings and data](#keeping-data-through-upgrades).

```bash
cp .env.example .env
```

The example file has the minimum local bootstrap values uncommented, so
for a first run you usually only need to generate and fill the encryption key.

Generate an encryption key:

```bash
openssl rand -base64 32
```

Put that generated value into:

```dotenv
SECURITY_TOKEN_ENCRYPTION_KEY=<base64-32-byte-key>
```

For a normal first run, these minimum values are already present in
`.env.example`:

```dotenv
INBOXBRIDGE_REQUIRE_EXISTING_DATABASE=auto
JDBC_URL=jdbc:postgresql://postgres:5432/inboxbridge?sslmode=verify-full&sslrootcert=/etc/inboxbridge/certs/ca.crt
JDBC_USERNAME=inboxbridge
JDBC_PASSWORD=inboxbridge
PUBLIC_HOSTNAME=localhost
PUBLIC_PORT=3000
SECURITY_TOKEN_ENCRYPTION_KEY=<base64-32-byte-key>
SECURITY_TOKEN_ENCRYPTION_KEY_ID=v1
```

InboxBridge now derives the browser-facing HTTPS URL as
`https://${PUBLIC_HOSTNAME}:${PUBLIC_PORT}` by default. If you need a custom
scheme or a more unusual public URL shape, you can still override it with
`PUBLIC_BASE_URL`.

### 2. Start the stack

```bash
docker compose up --build
```

Services:

- Admin UI: `https://localhost:3000`
- Remote control page: `https://localhost:3000/remote`
- Backend HTTPS: `https://inboxbridge:8443` (internal Docker network)
- Backend and PostgreSQL stay on the internal Docker network and are not published to the host by default

The first startup generates certificates in `./certs`. Each service receives
only its own TLS key and the public CA certificate; the CA signing key stays
with certificate bootstrap. Fresh installations copied from `.env.example`
bind the frontend to `127.0.0.1`. After changing the initial admin password, set
`PUBLIC_BIND_ADDRESS` to an explicit LAN/tailnet address or `0.0.0.0` if remote
access is required. Existing installations without that variable keep their
previous network access when upgrading.

The bundled HTTPS frontend, PostgreSQL 18 and Java mail clients prefer hybrid post-quantum
key exchange (X25519MLKEM768) with compatible TLS 1.3 peers. Older peers can
still use secure classical TLS. The web app and browser extension warn when
the HTTPS endpoint reports classical key exchange. See [TLS and external
proxies](docs/SETUP.md#tls-connection-warnings) for the limits of this check.
[Encrypted configuration backups](docs/SETUP.md#configuration-backups)
default to ML-KEM-768 for offline recovery.

### 3. Sign in

Bootstrap credentials:

- username: `admin`
- password: `nimda`

After signing in:

1. Change the bootstrap password.
2. Open `My Destination Mailbox` and connect the mailbox that should receive imported mail.
3. Open `My Source Email Accounts` and add at least one source mailbox.
4. Run a poll and confirm the messages arrive in the destination mailbox.

## Configuration Overview

### Minimum configuration to explore the app

You do not need Google or Microsoft OAuth credentials just to start the stack,
sign in, and explore the UI.

With only the minimum bootstrap values, you can:

- sign in to the admin UI
- change the bootstrap password
- create users in multi-user mode
- configure destination and source mailboxes in the browser
- review sessions and security settings
- use passkeys if your browser and hostname setup support them

### Minimum configuration to import mail

To actually import messages, you need:

- the minimum bootstrap setup above
- one configured destination mailbox
- at least one configured source mailbox
- OAuth app credentials for any OAuth-based provider flow you choose to use

For example, if you want Gmail as the destination provider, you must first
create a Google Cloud project and OAuth client for InboxBridge.

### Important `.env` values

These are the settings most operators care about first:

- `PUBLIC_HOSTNAME`: browser-facing hostname used for local TLS SAN generation and derived HTTPS defaults
- `PUBLIC_PORT`: published HTTPS port for the admin UI and remote page; Docker Compose maps this host port to the frontend container
- `PUBLIC_BASE_URL`: optional override for the canonical public HTTPS URL when it should differ from `https://${PUBLIC_HOSTNAME}:${PUBLIC_PORT}`
- `MULTI_USER_ENABLED`: choose single-user or multi-user mode
- `SECRET_PROVIDER_MODE`: selects the deployment secret-provider mode; `LOCAL`, `OPENBAO_TRANSIT`, `VAULT_TRANSIT`, and the first `SPLIT_KEY` implementation are available
- `SECURITY_TOKEN_ENCRYPTION_KEY`: required for encrypted UI-managed secrets and browser OAuth exchange
- `SECURITY_TOKEN_ENCRYPTION_KEY_ID`: key label stored with encrypted data
- `SECURITY_TOKEN_ENCRYPTION_LEGACY_KEYS`: optional comma-separated `keyId:base64Key` list used to keep older encrypted records decryptable during key rotation
- `SECURITY_PASSKEY_*`: passkey/WebAuthn settings
- `MAIL_ACCOUNT_<n>__...`: optional env-managed source mailbox definitions
- `MAIL_ACCOUNT_<n>__FOLDER_LABEL_MAPPINGS`: optional IMAP-folder-to-Gmail-label overrides such as `INBOX=Imported/Inbox;Junk=SPAM`
- `MAIL_ACCOUNT_<n>__SPAM_JUNK_STRATEGY` and `MAIL_ACCOUNT_<n>__SPAM_JUNK_SOURCE_FOLDERS`: optional IMAP spam/junk import controls; `IMPORT_AND_ROUTE` preserves messages from every configured source spam or junk folder in Gmail `SPAM` or the destination spam/junk folder. The older singular `MAIL_ACCOUNT_<n>__SPAM_JUNK_SOURCE_FOLDER` still works for one-folder configs.
- `GOOGLE_*`: shared Google OAuth app settings for Gmail destination flows
- `MICROSOFT_*`: shared Microsoft OAuth app settings for Outlook flows
- `TLS_FRONTEND_CERT_HOSTNAMES` and `TLS_BACKEND_CERT_HOSTNAMES`: extra hostnames to include in generated local certificates
- `TLS_POSTGRES_CERT_HOSTNAMES`: extra hostnames to include in the generated PostgreSQL TLS certificate

## OAuth And Provider Setup

Use these docs when you are ready to connect real providers:

- [Setup Guide](docs/SETUP.md)
- [OAuth Setup](docs/OAUTH_SETUP.md)
- [Trust the local CA](docs/TRUST_LOCAL_CA.md)
- [Architecture Notes](docs/ARCHITECTURE.md)
- [Stronger Secret Management Design](docs/SECRET_MANAGEMENT_HARDENING.md)

Quick callback defaults:

- Google: `https://localhost:3000/api/google-oauth/callback`
- Microsoft: `https://localhost:3000/api/microsoft-oauth/callback`

If you deploy on another hostname or port, set `PUBLIC_HOSTNAME` / `PUBLIC_PORT`
and use a certificate that matches that host. Keep `PUBLIC_BASE_URL` for cases
where you need to override the derived URL explicitly.

## Remote Control

InboxBridge includes a smaller mobile-friendly interface at `/remote`.

It is useful when you want to:

- trigger a poll from a phone
- check live poll progress quickly
- pause, resume, stop, retry, or reprioritize a live run
- expose a simpler control surface behind your normal HTTPS access controls

The remote page uses its own scoped session model instead of reusing the main admin UI session.

## Browser Extensions

InboxBridge also provides browser-toolbar extensions for Chrome, Edge, other
Chromium-based browsers, and Firefox. They are a compact companion to your
self-hosted InboxBridge instance: they do not read or modify mail in the
browser, and they do not replace the admin UI for mailbox configuration.

From the extension, you can:

- see the latest per-user poll summary and sources that need attention
- start a user-scoped manual poll from the popup or toolbar context menu
- follow live polling state through the toolbar icon and badge
- receive optional grouped notifications for source errors and successful
  extension-started polls
- use the signed-in InboxBridge language and theme, or choose local overrides

Each extension signs in directly to the configured HTTPS InboxBridge origin.
Password accounts authenticate in extension Settings, while passkey-backed
accounts complete a secure handoff through the normal InboxBridge sign-in page
and explicitly approve the extension connection. Approve only a sign-in you
started from your own extension.
Extension access is kept separate from the main browser session, uses
short-lived access tokens with rotating refresh tokens, and stores its local
authentication bundle encrypted. Host and active-tab access are requested only
when needed, and connected extensions can be reviewed or revoked under
`Security -> Sessions -> Browser extensions`.

Current browser support:

- **Chrome, Edge, and other Chromium browsers:** implemented; available as a
  manual-install build and packaged `.zip`
- **Firefox:** implemented; available as a temporary manual-install build and
  packaged `.xpi` for signing or distribution
- **Safari:** planned; the Apple-specific packaging target is not implemented
  yet

See the [browser-extension overview](browser-extensions/README.md) for the
support matrix and the [Chromium](browser-extensions/chromium/README.md) or
[Firefox](browser-extensions/firefox/README.md) guide for build, installation,
and setup instructions. Release builds also publish the packaged Chromium and
Firefox artifacts alongside the main InboxBridge bundle.

## Config-file-only Source Setup

InboxBridge's recommended day-to-day path is the web UI because it can encrypt
stored mailbox secrets. If you prefer a small, auditable deployment file for a
personal instance, you can still define source accounts in `.env`:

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
```

Use `.env` accounts when you want file-based operation and accept that those
mailbox secrets are operator-managed plaintext configuration. Use UI-managed
accounts when you want encrypted secret storage, connection testing, folder
discovery, live diagnostics, and browser OAuth flows.

## Compared With Tiny Gmail-only Importers

Projects such as [Turbogmailify](https://github.com/YoRyan/turbogmailify)
optimize for a very small Gmail-only tool configured by a file. That is a good
fit when you want the smallest possible audit surface and do not need a web UI,
PostgreSQL, multi-user operation, POP3, IMAP destinations, encrypted
browser-managed setup, live controls, or operator diagnostics.

InboxBridge is intentionally broader. It is a better fit when you want the same
self-hosted “one Gmail inbox, many source accounts” workflow plus:

- Gmail API or IMAP APPEND destinations
- IMAP and POP3 sources
- multi-folder IMAP polling and per-folder IMAP IDLE
- POP3 UIDL checkpoints
- encrypted UI-managed passwords and OAuth refresh tokens
- redacted and encrypted backup exports for operator-controlled recovery planning
- a full admin UI, `/remote`, browser extensions, and live troubleshooting

The tradeoff is real: InboxBridge has more moving parts. The win is that those
parts support safer setup, more providers, more control surfaces, and better
visibility when imports fail.

## Security Notes

- UI-managed OAuth tokens and mailbox secrets are intended to be stored encrypted in PostgreSQL.
- InboxBridge now supports stronger deployment-level secret custody through `LOCAL`, `OPENBAO_TRANSIT`, `VAULT_TRANSIT`, and the first `SPLIT_KEY` implementation, with admin-side migration targets, provider diagnostics, rotation plans, and guided re-encryption under `Administration -> Authentication Security -> Secret management`.
- Browser-based Google and Microsoft OAuth exchange requires `SECURITY_TOKEN_ENCRYPTION_KEY`.
- `.env` values are operator-managed configuration and are not encrypted by InboxBridge.
- Passkeys work best on one stable hostname rather than a mix of unrelated hostnames or raw IP addresses.

If a Gmail account is unlinked locally but Google-side revocation fails, the remaining Google grant can be removed manually from `myaccount.google.com` under `Security -> Manage third-party access -> InboxBridge`.

## Keeping data through upgrades

Follow the [upgrade guide](docs/UPGRADE.md) in
the original Compose project. Back up the database together with its encryption
keys before updating. Keep the existing volume, `.env` and `certs/`. With the
new release files in place, use `bash scripts/upgrade.sh` to check for interrupted PostgreSQL 16 shutdowns before starting Compose.
Never add `-v` to an upgrade. If the database check fails, stop and locate the
original storage before continuing. The standard deployment [migrates PostgreSQL 16 to 18](docs/SETUP.md#postgresql-16-to-18)
automatically. Allow downtime and extra storage for the verified copy.
Keep both volumes after the upgrade.
See [why PostgreSQL 18](docs/UPGRADE.md#why-postgresql-18) for its support
window and database TLS options.

## Local TLS Notes

The Docker Compose setup creates a local certificate authority and signs the frontend/backend certificates with it.

If your browser still shows a certificate warning, trust [`certs/ca.crt`](certs/ca.crt) on the device that will open InboxBridge. This matters for:

- passkeys / WebAuthn
- secure browser APIs such as geolocation
- PWA installation for `/remote`

If you want LAN or Tailscale access, prefer a real hostname covered by the certificate instead of a raw IP address.

## License And Disclaimer

InboxBridge is licensed under the Apache License 2.0. See [LICENSE](LICENSE).

This project is provided on an `AS IS` basis, without warranties or conditions of any kind, express or implied, and is used at your own risk.

You are responsible for reviewing, testing, securing, and operating InboxBridge in your own environment, including how it handles credentials, imported mail, OAuth configuration, TLS, backups, and user access.

InboxBridge is not a managed service, legal/compliance product, or security guarantee.

## AI Disclosure

This project was built with the help of AI-assisted tooling.

AI assistance was used to help design, implement, refactor, test, and document parts of the project, with human review and direction by the repository owner. Users and contributors should still review the code, configuration, and behavior carefully before relying on it in any environment.

## Technology Stack

- Java 25
- Quarkus 3.40.2.1 LTS
- React 19
- Vite 8
- PostgreSQL 18
- Flyway
- Docker Compose

## Project Documentation

- Main setup: [docs/SETUP.md](docs/SETUP.md)
- OAuth details: [docs/OAUTH_SETUP.md](docs/OAUTH_SETUP.md)
- Architecture: [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md)
- Local certificate trust: [docs/TRUST_LOCAL_CA.md](docs/TRUST_LOCAL_CA.md)
- Admin UI notes: [admin-ui/README.md](admin-ui/README.md)
- Browser extensions: [browser-extensions/README.md](browser-extensions/README.md)

## Community

- Contributing guide: [CONTRIBUTING.md](CONTRIBUTING.md)
- Security policy: [SECURITY.md](SECURITY.md)
- Code of conduct: [CODE_OF_CONDUCT.md](CODE_OF_CONDUCT.md)

## Current Version

For the latest published InboxBridge version, see the [GitHub Releases page](https://github.com/tdferreira/inboxbridge/releases). A running instance displays its embedded UI version on both sign-in screens and in Preferences after main-app sign-in. Administrators can [check for updates](docs/SETUP.md#release-notices) manually or enable daily server checks in Preferences. Automatic checks are off by default. Use the [upgrade guide](docs/SETUP.md#upgrade-an-existing-installation) for release-by-release deployment steps.
