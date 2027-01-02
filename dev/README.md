# Container-only development

Open the repository root in your preferred editor. For AI-assisted work, see
[Working with coding agents](../CONTRIBUTING.md#working-with-coding-agents).

Install and start Docker Desktop. Git and the macOS
OpenSSL utility are the only other host prerequisites. Java 25/Maven 3.10 and Node 26
run in disposable containers. No host language package installation is needed.

```sh
./scripts/dev doctor
./scripts/dev test-backend
./scripts/dev test-frontend
./scripts/dev build
./scripts/dev up
./scripts/dev status
```

Open https://localhost:3000. The initial upstream credentials are admin / nimda;
change them before configuring test accounts. Polling is disabled initially.
Only the frontend is published, bound to loopback (host 3000 to internal 8443). Backend and PostgreSQL use
TLS with certificates generated inside a dedicated Docker volume.

The frontend image sets read-only permissions on public Nginx configuration
so a checkout created with `umask 077` works without relaxing host file permissions.
Run `./scripts/dev security-runtime` after startup to check HTTPS and container isolation.
For a custom port, pass `--base-url https://localhost:3001` with the matching port.

To export the public development CA, use `./scripts/dev ca`; the certificate is
written to `.dev-local/ca.crt`. See `docs/TRUST_LOCAL_CA.md` if you choose to trust
it for browser/passkey testing. Setup does not alter the macOS trust store.
A browser certificate warning is expected until that separate step is completed.

The wrapper never loads `.env`. It generates a separate random development
key in `.dev-local/` with restrictive permissions; never commit or print it.
Database credentials in Compose are synthetic and for this local stack only.
Never connect the development stack to a production database or real mailboxes
unless you explicitly intend an end-to-end test.

Additional commands:

```sh
./scripts/dev backend -B -Dtest=PollingServiceTest test
./scripts/dev frontend node ../site/test-config-generator.mjs
./scripts/dev logs --tail 100
./scripts/dev down
```

Language caches and frontend node_modules live in project-scoped Docker volumes.
Backend target/ and frontend dist/ are generated in the checkout (Git-ignored)
so the runtime images can consume the tested build outputs. Build is separate
from testing: always run relevant tests before submitting a contribution.
`up` recreates runtime containers; run `build` first after changing source code.
`down` retains database, certificates and cache volumes.

The backend tooling container has access to Docker's socket for Testcontainers
(PostgreSQL/OpenBao/Vault integration tests). That grants control of Docker
Desktop; only run trusted project tests. Ordinary runtime containers have no
socket mount. No Docker-in-Docker daemon is started.

Each checkout gets a distinct Compose project name, persisted in
`.dev-local/project-name` so moving the checkout keeps its volumes. For concurrent stacks set
`DEV_PORT=3001 ./scripts/dev up` (use the same port for subsequent commands).
`DEV_PROJECT` can override the namespace; keep it stable to retain the matching
key/database pair. This is independent of the NAS deployment.

This setup builds modified sources. The sibling inboxbridge-containers repository
continues to package official releases; its release manifest and published image
tags are not modified by local development.

Before upgrading, run `./scripts/dev down`. The `up` command now stops the
development project first and uses the host upgrade checks. Keep other
volume users stopped. To rehearse an interrupted 16 primary with synthetic
data only, run `bash scripts/validation/test-postgres18-compose.sh --crash`.
The development stack migrates
the old `database` volume (including nested `pgdata`) to `database18` using
the same offline workers. Keep both volumes and the project name. TLS keys are staged
outside the database volume. A reused CA signals an existing installation.

The development stack follows upstream certificate isolation: cert-init alone
mounts the complete CA volume; backend/frontend/PostgreSQL mount their own leaf
subdirectory plus the public CA. Application UIDs are 10001 and 101.
`./scripts/dev security-static` checks upstream workflows, ingress compatibility
and ephemeral certificate bootstrap; `./scripts/dev security-runtime` verifies
the namespaced stack using only the exported public CA and anonymous requests.
The frontend tooling installs the npm version declared in package.json inside
its disposable container, not on macOS.

The backend requires Eclipse Temurin 25.0.5.1+2 or a later patched Java 25.
The development builder and runtime pin multi-platform images. The Java4Shell
workaround is retired. See [the audit](../docs/DEPENDENCIES.md).

After `./scripts/dev up`, run `./scripts/dev security-post-quantum` to check
CA and hostname verification, hybrid TLS and classical compatibility inside
the development network. Run `./scripts/dev frontend node --test ../scripts/backup/decrypt-config-backup.test.mjs`
for offline recovery tests. These checks use synthetic data.

### PostgreSQL 18 and 19 rehearsals

Run `./scripts/dev test-postgres18` or `./scripts/dev test-postgres19` separately
from normal Maven builds. These use disposable 18.7 or 19.0 containers for the four PostgreSQL-backed
Quarkus suites. The standalone tests upgrade fixtures from each distinct
schema through v0.8.5 on 16.16, check stored credentials, users and import
records, and repeat migration to check idempotence. Another test migrates a synthetic PostgreSQL 16.16 database
with Flyway and restores a logical dump using the selected target tools into a fresh cluster.
Only this profile adds Flyway's BOM-managed PostgreSQL module to the standalone
test classpath. Neither database uses the development volume. CI passes a
synthetic v0.1.0 dump to the release smoke test before the current application
starts. It checks the original account and import after application startup
and recreation. The test also exercises the bundled 16-to-18 transfer with synthetic
data, plain Compose down/up, cluster identities, the external volume, actual TLS and a switch back to 16. Use
`python3 scripts/validation/test-postgres-storage.py` for offline guards.
See [upgrade criteria](../docs/DEPENDENCIES.md#postgresql-19-decision).

### PostgreSQL 18 Compose upgrade

Run `./scripts/dev test-postgres18-compose` with Docker available. It builds
the application images and uses two disposable Compose projects for a direct
upgrade from a populated V45 database and a fresh 18 installation. CI uses
the packaged release images. The test runs plain `docker compose down &&
docker compose up -d`, verifies the original volume contents, checks the
selected JDBC key exchange and confirms new writes survive another restart.
It also simulates a missing 18 volume. The test uses synthetic credentials
and temporarily enables Java TLS diagnostics. Never enable those diagnostics
on a real deployment to run this check.

The quick CI storage check also runs plain down/up against a running 16
cluster with nested PGDATA. The full check hashes the stopped source before
and after migration. Both exercise the standard deployment file.

### Browser privacy regression

After building and starting the isolated stack, run the following from the
repository root. The disposable tools container installs Playwright and
browser libraries, then runs the browsers as an unprivileged user. No test
account, provider key or real location is needed. The test serves the actual
bundle and headers through Playwright routing and intercepts all API requests
and external navigations. It simulates permission denial and reset, checks the main and Go sign-in
pages, ALTCHA registration and admin Preferences, and fails on unexpected
external requests or CSP violations.

```sh
./scripts/dev frontend sh -ec '
  mkdir /tmp/browsers && cd /tmp/browsers
  npm install --ignore-scripts --no-fund --save-exact playwright@1.66.1
  npm audit --audit-level=high
  ./node_modules/.bin/playwright install-deps chromium firefox webkit
  chown -R node:node /tmp/browsers
  exec su -s /bin/sh node -c "./node_modules/.bin/playwright install chromium firefox webkit &&
    node /workspace/scripts/validation/test-browser-privacy.mjs"
'
```

For the proxy variant, run the release frontend image as `privacy-proxy`
on the same isolated development network with `TLS_ENABLED=false`,
`PUBLIC_HOSTNAME=inboxbridge.example.test` and no published port. Append
`--proxy` to the Node command. The test supplies the HTTPS browser origin
and passes the exact host to the private HTTP ingress.
