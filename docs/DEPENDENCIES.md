# Dependency policy and audit

## Selection policy

Prefer the latest patched LTS release offered for the distribution already used
by InboxBridge. Check the release lifecycle and published security advisories
before choosing a version. If its latest LTS patch still has a major applicable
security flaw, use the latest stable release that fixes that flaw instead.
For projects without an applicable LTS offering, use the latest compatible
stable release. A commercial edition's LTS offering does not make an open-source
edition an LTS product or authorize changing licenses or editions.

Review frontend packages, backend dependencies and plugins, GitHub Actions,
package managers, build/runtime images, bootstrap images, and integration-test
images. Include transitive dependencies and renamed artifacts: a version check
against an obsolete Maven coordinate can miss an entire supported release line.
Keep framework-managed libraries aligned through the selected framework BOM.
Do not replace a stable dependency with an alpha, beta, milestone, or release
candidate merely because a version listing puts it first.

High/critical advisories and active exploitation warrant applicability review.
A scanner result identifies a package/version match, not proof that the
application executes the affected path. Prefer patched releases and remove
unneeded vulnerable components where practical; retain and report unresolved
findings rather than silently suppressing them. If no corrected upstream image
exists, document the gap instead of assuming that a floating tag is patched.
Database major upgrades require a separate backup, migration, and recovery plan.

Dependabot provides update visibility, but cannot express this dynamic policy.
Its proposals still need lifecycle/security review and checks for image strings
embedded in test code.

## Compatibility follow-up, 2026-12-28

The earlier audit below covers the dependency refresh. This follow-up checked
the eleven open Dependabot proposals, project manifests, the lockfile,
the existing Maven resolution report and upstream releases. No additional
stable update was identified for the 11 direct frontend packages, npm,
web-ext, the nine pinned Actions, the independently versioned Maven libraries
and plugins, or the selected Java, Maven, Node, Nginx, Alpine and test image
lines. Gitleaks 8.30.1 and Semgrep 1.190.0 remain the scanner pins.
The available report lists 326 resolved Maven coordinates and the lockfile
has 171 package entries. Docker access was unavailable for a fresh full
transitive version comparison, advisory scan, image inspection or runtime
tests. The earlier results do not validate the new code.

Run the Build workflow manually for a current registry comparison. Its
`Report available dependency updates` step checks the resolved Maven graph
(including test libraries), declared plugins and npm lockfile with indirect
dependencies. It creates a temporary POM from the resolved artifacts so that
unused members of the Quarkus BOM stay out of the report. The reporting
[plugin](https://mvnrepository.com/artifact/org.codehaus.mojo/versions-maven-plugin/2.26.0)
has transitive advisory matches and runs only on the hosted runner with
read-only permissions. Review proposed upgrades against the platform and
security policy above. Registry results alone cannot establish compatibility.

| Component | Current | Newer upstream release | Decision |
| --- | --- | --- | --- |
| PostgreSQL | 18.7 | [19.0](https://www.postgresql.org/support/versioning/) | Isolated evaluation only |
| Quarkus | 3.40.2.1 LTS | [4.0.2.1](https://quarkus.io/blog/quarkus-4-0-2-1-released/) | Retain patched LTS platform |
| pgJDBC | 42.7.14 | [42.7.15](https://github.com/pgjdbc/pgjdbc/releases/tag/REL42.7.15) | Prioritize a patched platform, independently of the server major |
| Flyway | 12.0.0 | [13.15.0](https://github.com/flyway/flyway/releases/tag/flyway-13.15.0) | Keep engine and database module aligned with Quarkus |
| Hibernate ORM | 7.4.17.Final | [7.4.18.Final](https://hibernate.org/orm/releases/7.4/) | Track through Quarkus |
| OpenTelemetry API | 1.62.0 | [1.67.0](https://github.com/advisories/GHSA-ccrj-gw8r-854m) | Fix for the outstanding advisory below |
| Mockito | 5.21.0 | [5.25.0](https://github.com/mockito/mockito/releases/tag/v5.25.0) | Test-only, managed by Quarkus |

The previous OSV result is incomplete. pgJDBC 42.7.15 fixes multiple issues,
including [TLS option handling](https://github.com/pgjdbc/pgjdbc/security/advisories/GHSA-3mrw-838h-x9j9),
[catalog lookup](https://github.com/pgjdbc/pgjdbc/security/advisories/GHSA-j75g-99q3-vr5c)
and [request recovery](https://github.com/pgjdbc/pgjdbc/security/advisories/GHSA-cww3-qmc2-mjmr).
The shipped JDBC URL explicitly sets `sslmode=verify-full`. No default simple
query mode, application use of `setBinaryStream` or service-file override was
found. Review operator overrides and untrusted roles with schema creation
rights. This review does not clear all driver findings. Verify the actual
packaged driver after the next BOM update.

### PostgreSQL 18 qualification

[18.7](https://www.postgresql.org/support/security/18/) is the bundled default.
The official Debian images for 16.16 and 18.7 supply the isolated transfer
workers. The [upgrade](SETUP.md#postgresql-16-to-18) preserves the 16 volume.
Run [the Compose rehearsal](../dev/README.md#postgresql-18-compose-upgrade)
alongside the release checks. It verifies the actual JDBC ServerHello,
hybrid preference and classical fallback. The build also tests Flyway
against all released schema versions before publication.

### PostgreSQL 19 decision

Keep 18.7. PostgreSQL supports the 18 line through 2030-11-14.
[Flyway's compatibility matrix](https://documentation.red-gate.com/flyway/getting-started-with-flyway/system-requirements/supported-databases-and-versions)
lists PostgreSQL through 18. Compatibility of the deployed engine with 19
remains unverified. PostgreSQL 19's [default TLS groups](https://www.postgresql.org/docs/19/runtime-config-connection.html#GUC-SSL-GROUPS)
are X25519 and P-256. A server upgrade alone will not enable hybrid database TLS.

Before changing the default:

1. Run the existing 16 and 18 suites and [the isolated 19 rehearsal](../dev/README.md#postgresql-18-and-19-rehearsals).
   Check Flyway validation, Hibernate startup, authenticated endpoints, IDLE
   scheduling, secret rotation, deduplication and post-restore writes.
2. Test the packaged app with a new volume mounted at `/var/lib/postgresql`.
   [Official images since 18](https://github.com/docker-library/docs/blob/master/postgres/README.md)
   use a version-specific data directory. Keep TLS material outside PGDATA. Verify persistence
   after recreation, JDBC hostname checks, hybrid negotiation with an explicit
   supported group policy and classical fallback. Never attach the 16 or 18 data
   directory to 19.
3. Rehearse a [logical restore or pg_upgrade](https://www.postgresql.org/docs/19/upgrading.html)
   on isolated copies, including roles and grants, collation/index checks,
   sequence state, full row counts and encrypted records with the matching keys.
   Keep external delivery disabled throughout. Verify a restore to 18 as well.
4. Before an approved cutover, pause writes and polling, take a final verified
   backup and retain the original cluster. Roll back before accepting new
   writes or reconcile them first. Resuming a stale cluster can repeat imports.

## Audit dated 2026-12-28

The GitHub CLI listed eleven open Dependabot PRs. Their proposed changes
were reviewed together. Ten are included or superseded by compatible updates.
PR #128 proposes a major framework migration. InboxBridge stays on the
[patched Quarkus 3.40 LTS line](https://quarkus.io/blog/quarkus-3-40-2-1-released/)
for CVE-2026-121840 and CVE-2026-121844. This keeps the managed platform
aligned and avoids mixing a Quarkus 4 migration into the security update.

| PR | Dependency | Proposed | Selected |
| --- | --- | --- | --- |
| #124 | Testing Library jest-dom | 8.0.0 | 8.0.0 |
| #127 | GreenMail JUnit 5 | 2.1.16 | 2.1.19 |
| #128 | Quarkus BOM and plugin | 4.0.1 | 3.40.2.1 LTS |
| #129 | Vite | 8.4.0 | 8.4.6 |
| #130 | Recharts | 3.11.3 | 3.11.3 |
| #131 | Vitest V8 coverage | 5.1.2 | 5.1.2 with matching Vitest |
| #132 | React Router DOM | 7.18.7 | 7.18.8 |
| #133 | actions/setup-node | 7.2.0 | 7.2.0, pinned commit |
| #134 | Nginx Alpine | 1.31.11 | 1.31.11 across all frontend builds |
| #135 | es-toolkit | 1.54.0 | 1.54.0 via Recharts |
| #136 | actions/upload-pages-artifact | 5.0.1 | 5.0.1, pinned commit |

The single open Dependabot alert concerned [es-toolkit](https://github.com/advisories/GHSA-mc5p-3gj7-h877).
The lockfile is above the 1.53.1 fix. Also reviewed the [Nginx security
advisories](https://nginx.org/en/security_advisories.html) for the selected patch.
The frontend uses Node 26.15.1 LTS, npm 12.2.3, jsdom 31.3.0 and React plugin
6.4.0. Firefox signing uses web-ext 10.10.0. The backend uses Maven 3.10.3,
Surefire and Failsafe 3.7.0 and org.json 20261213. PostgreSQL stays on the
16.16 patch with the existing data layout. Bootstrap uses Alpine 3.25.1.
OpenBao 2.7.4 and Vault Community 2.2.3 are test-only containers. The source
scanner uses Semgrep 1.190.0.

### Temurin and transport

The [Temurin November security update](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell)
fixes CVE-2026-114938. Both Linux amd64 and arm64 Maven and JRE images reported
25.0.5.1+2. The Base64 intrinsic workaround is retired. The build and runtime
manifests are pinned by digest. Their publication dates (December 17 and 21)
precede the [Adoptium build infrastructure announcement](https://github.com/adoptium/adoptium.net/pull/1606).
This timing alone cannot establish provenance. Recheck upstream guidance
before updating the pins. CI requests signature verification and checks
the installed version before invoking Maven. Both smoke modes verify the JRE.

[JSSE](https://www.oracle.com/java/technologies/javase/25-0-5-relnotes.html)
and [Nginx with OpenSSL 3.5](https://blog.nginx.org/blog/pqc-nginx) prefer
X25519MLKEM768 with compatible peers. The TLS smoke check verified the CA,
hostname and TLS 1.3 group for Nginx and Quarkus, a hybrid-only connection,
classical X25519 fallback, a classical-first offer to Nginx and TLS 1.2
compatibility at the edge. Synthetic GreenMail IMAPS delivery negotiated
X25519MLKEM768 by default and X25519 in a separate classical-only run.
Untrusted certificates remained rejected on credential-bearing connections.

[PostgreSQL 16](https://www.postgresql.org/docs/16/runtime-config-connection.html#GUC-SSL-ECDH-CURVE)
uses a single ECDH curve. The local database negotiated TLS 1.3 with P-256.
The setup generator and example use `sslmode=verify-full` with the public CA.
Existing overrides and external reverse proxies remain operator-controlled.
Default certificate authentication remains RSA. Local secret storage stays
AES-256-GCM. New encrypted exports default to ML-KEM-768 and AES-256-GCM.
See [backup recovery](SETUP.md#configuration-backups) for the RSA opt-in.

### Compatibility and residual findings

- A clean build passed 827 backend tests and 34 packaged API tests. Frontend
  validation passed 695 tests with V8 coverage, the production build, peer
  checks, the 81 Chromium and 11 Firefox tests and public-site generation.
  Four recovery tests passed. Java-generated ML-KEM and RSA test exports
  also decrypted successfully in the offline Node tool. Both release image
  modes and the isolated development deployment passed runtime checks.
- npm reported no audit findings or outdated direct dependencies. OSV returned
  one advisory across 326 resolved Maven coordinates.
  [OpenTelemetry API 1.62.0](https://github.com/advisories/GHSA-ccrj-gw8r-854m)
  can spend excessive CPU parsing W3C tracestate. The fix is in 1.67.0.
  There is no Quarkus OpenTelemetry extension or explicit trace extraction
  in this application. Retain the BOM and revisit with the next LTS patch.
- Trivy 0.77.0 found no HIGH or CRITICAL matches in the rebuilt local release
  images after upgrading Ubuntu login/passwd and the Nginx Alpine packages.
  Bootstrap upgrades BusyBox alongside OpenSSL. Repeat scans after rebuilds
  and for each published architecture.
- The upstream PostgreSQL 16.16 image still has HIGH and CRITICAL matches.
  Critical ones include libxml2 (CVE-2026-6653, no Debian fix reported) and
  Go TLS inside gosu (CVE-2025-68121). The application does not send XML to
  PostgreSQL for parsing. The entrypoint uses gosu to drop privileges and
  PostgreSQL handles database TLS. Keep the database private and refresh
  upstream patches. No database or volume migration was attempted.
- Build-only Maven and Node images still report OS, bundled Go and npm
  findings. Test-only OpenBao and Vault images retain BusyBox, go-jose and
  Snowflake driver findings. The tests exercise transit encryption with
  ephemeral data. They do not configure JWT authentication or Snowflake.
  These matches are outside the shipped application images.
- Semgrep ran 421 rules on 647 files. Eleven warnings cover five forwarded
  host uses, five unauthenticated mail capability probe operations and the
  JCA RSA-OAEP transformation for legacy exports. See the [security
  review](SECURITY_REVIEW.md#scan-scope-and-triage) for applicability.
  Semgrep reported a shell parser warning for `docker/cert-init.sh`. Shell
  syntax, certificate isolation and repeated startup passed separately.

## Audit dated 2026-11-18

The nine open Dependabot PRs were reviewed together. The working tree includes
each proposal or a newer compatible stable release; the upstream PRs remain
open, and each original PR has a successful Build workflow with the maintainer
approval gate still waiting. Vitest and its coverage provider are upgraded together because their
peer versions must match.

| Dependabot PR | Proposed update | Selected update |
| --- | --- | --- |
| [#112](https://github.com/tdferreira/inboxbridge/pull/112) | Failsafe 3.6.1 | Surefire and Failsafe 3.6.1 |
| [#113](https://github.com/tdferreira/inboxbridge/pull/113) | GreenMail 2.1.15 | 2.1.15 |
| [#114](https://github.com/tdferreira/inboxbridge/pull/114), [#115](https://github.com/tdferreira/inboxbridge/pull/115) | Vitest / coverage 5.1.0 | Both 5.1.1 |
| [#116](https://github.com/tdferreira/inboxbridge/pull/116) | React Router 7.18.5 | 7.18.6 |
| [#118](https://github.com/tdferreira/inboxbridge/pull/118) | setup-java 6.2.0 | 6.3.0, immutable release commit |
| [#119](https://github.com/tdferreira/inboxbridge/pull/119) | docker/login-action 4.8.0 | 4.8.0, immutable release commit |
| [#120](https://github.com/tdferreira/inboxbridge/pull/120) | Vite 8.3.7 | 8.3.8 |
| [#121](https://github.com/tdferreira/inboxbridge/pull/121) | plugin-react 6.3.0 | 6.3.0 |

Additional registry/release checks cover all direct packages, framework BOMs,
build plugins, Actions, and runtime/build/bootstrap/integration-test images.

| Component | Selected version | Compatibility decision |
| --- | --- | --- |
| Quarkus | 3.40.1.2 LTS | November security patch; retain platform-managed dependency alignment. Quarkus 4 CR is excluded. |
| Java | Temurin 25 LTS, currently 25.0.5+8 in Linux images | Retain Temurin at the operator's request; apply the Java4Shell mitigation below while patched images are pending. |
| Maven | 3.10.0 | Retain the current stable Maven line and Temurin builder. |
| Node.js | 26.13.1 LTS | Node 26 is now Active LTS; use it in frontend Docker/tooling and CI. |
| npm | 12.2.3 | Install the declared package manager before lockfile installation. |
| Nginx OSS | 1.31.9-alpine | November 18 security release, including HTTP/2, TLS request-body and resolver fixes; retain the existing mainline branch. |
| PostgreSQL | 16.16 | Apply the supported major's latest patch without a major/data-volume migration. |
| Alpine | 3.24.4 | Latest patch on the current bootstrap branch. |
| OpenBao / Vault Community test images | 2.7.2 / 2.2.2 | Security patch releases of the existing distributions/editions. |
| Recharts | 3.11.0 | Current stable; existing React 19 peer range remains supported. |
| jsdom | 31.0.1 | Current stable; Node engine range remains compatible with Node 26. |
| JaCoCo | 0.8.16 | Current stable; Java 25 instrumentation verified by the backend suite. |

React/React DOM 19.3.1, Testing Library React 16.3.3, jest-dom 7.0.1, Angus Mail
2.0.5, Commons Compress 1.28.0, WebAuthn 2.10.1, ALTCHA 2.1.1, JSON 20260814,
Testcontainers 2.0.5 and Compiler 3.16.0 remain current stable selections.
Angus 2.1 milestones, Maven 4/Compiler 4 prereleases and Quarkus 4 prereleases
are excluded. The other pinned Actions and Firefox web-ext 10.8.0 remain current.

### Java4Shell: mitigation while Temurin Linux patches are pending

Oracle's November 17 CSPU and the OpenJDK advisory identify CVE-2026-114938
(Java4Shell), a memory-corruption issue in the optimized Base64 decoder.
The fixed Java 25 release is 25.0.5.1. Fresh pulls of both
`eclipse-temurin:25-jre` and `maven:3.10-eclipse-temurin-25` still execute
Temurin 25.0.5+8. The Temurin 25.0.5.1+2 release currently has macOS arm64
assets but no Linux JDK/JRE assets, and Docker Hub has no 25.0.5.1 Temurin tags.
A new tag or a successful image pull alone does not establish remediation.

The project keeps Temurin and applies the researcher's published mitigation:

```text
JAVA_TOOL_OPTIONS=-XX:-UseBASE64Intrinsics
```

Every Java Docker build/runtime stage, development Maven tool container and
build/release CI JVM receives the option. It also applies to forked test JVMs
and the release image's supported custom Java command. Disabling the intrinsic
uses Java's regular Base64 implementation and can reduce Base64 throughput.
Preserve the option when supplying custom `JAVA_TOOL_OPTIONS`.

This mitigates Java4Shell; it does not install the November CSPU or address
its other JVM fixes. Keep this upstream patch gap explicit. Recheck both
amd64 and arm64 Linux builds, pull/rebuild every backend image, run the full
validation below, and inspect `java -version` inside the final containers
before replacing the workaround with a patched Temurin 25.0.5.1 or newer image.
Do not infer that the ARM development machine proves x86 production safety.

References:

- [Oracle November CSPU](https://www.oracle.com/security-alerts/cspunov2026.html) and [Java 25.0.5.1 release notes](https://www.oracle.com/java/technologies/javase/25-0-5-1-relnotes.html)
- [OpenJDK November 17 advisory](https://openjdk.org/groups/vulnerability/advisories/2026-11-17) and [Calif's disclosure and mitigation](https://calif.io/java4shell/)
- [Temurin release assets](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5.1%2B2) and [Temurin guidance](https://adoptium.net/news/2026/11/temurin-november-2026-cspu-java4shell/)
- [Quarkus 3.40.1.2](https://quarkus.io/blog/quarkus-3-40-1-2-released/), [Node release schedule](https://github.com/nodejs/Release/blob/main/schedule.json), and [Nginx advisories](https://nginx.org/en/security_advisories.html)
- [PostgreSQL 16.16](https://www.postgresql.org/docs/16/release-16-16.html), [OpenBao 2.7.2](https://github.com/openbao/openbao/releases/tag/v2.7.2), and [Vault 2.2.2](https://github.com/hashicorp/vault/releases/tag/v2.2.2)

### Compatibility validation and security results

The container-only validation uses Temurin 25 with the mitigation and Node
26.13.1 LTS. All 821 backend tests and 34 packaged REST smoke tests pass without
failures or skips, including GreenMail, PostgreSQL, OpenBao and Vault coverage.
The frontend passes all 695 tests in 105 files with V8 coverage and a production
build. Both extension suites (81 Chromium, 11 Firefox) and the public-site
configuration/DOM checks pass. `npm ls --all` has no invalid peer dependencies,
`npm outdated --json` is empty and `npm audit` reports no findings.

Workflow/security, ingress, certificate bootstrap, release helpers, privacy and
tracked-secret checks pass. Release images pass both internal HTTPS and external
proxy smoke tests, including the legacy custom Java command. The effective
`UseBASE64Intrinsics` flag is false in the runtime and in both amd64/arm64 base
checks. A fresh isolated development stack is healthy with HTTPS verification,
non-root services, private backend/database ports and valid Nginx configuration.
Browser CA trust and real-provider mailflow were not manually exercised.

OSV checked all 326 resolved backend entries, including test dependencies. Two
framework-managed advisories remain in the latest LTS BOM:

- [Guava CVE-2026-102554 / GHSA-xxph-c9ww-hj94](https://github.com/google/guava/security/advisories/GHSA-xxph-c9ww-hj94):
  WebAuthn transitively supplies Guava 33.6.0-jre; native Java deserialization
  can allocate excessive memory. Fixed in 33.7.2. No application
  `ObjectInputStream` or native-deserialization input path was found.
- [OpenTelemetry GHSA-ccrj-gw8r-854m](https://github.com/open-telemetry/opentelemetry-java/security/advisories/GHSA-ccrj-gw8r-854m):
  scheduler instrumentation supplies API 1.62.0; crafted W3C tracestate parsing
  can consume excessive CPU, fixed in 1.67.0. The app does not install the
  Quarkus OpenTelemetry extension or directly invoke the affected extractor.

These are inventory findings without a demonstrated affected application path.
Keep the platform aligned rather than independently overriding related libraries;
recheck the next Quarkus LTS patch. This is an applicability assessment, not a
claim that the vulnerable packages are absent.

Trivy 0.76.2 scanned the public images and exported rebuilt release images
without Docker socket access. Results are dated inventory matches, not a claim
that a clean scan proves safety:

| Inspected image | HIGH / CRITICAL matches | Remaining finding |
| --- | --- | --- |
| Rebuilt backend | 1 / 0 | Guava 33.6.0-jre, assessed above. |
| Rebuilt frontend | 0 / 0 | Nginx 1.31.9 with available Alpine package upgrades. |
| Temurin base / Alpine bootstrap | 0 / 0 | Scanner output does not establish JVM CSPU coverage; the Java patch gap above remains. |
| Downloaded Maven dependency/plugin cache | 6 / 0 | Guava plus tool/test-side BeanUtils 1.9.4 (CVE-2025-48734), shaded HttpCore 5.3.6 (CVE-2026-54399 / CVE-2026-54428), and Plexus Utils 3.0.24/3.6.0 (CVE-2025-67030). Cache inventory includes audit tooling; these extra jars are absent from the application runtime scan. |
| Maven base | 1 / 0 | Maven's own Guava 33.7.1-jre has the same deserialization advisory. No newer stable Maven distribution was available. |
| Node 26 Alpine base | 6 / 0 | Bundled npm has old Undici/brace-expansion; the project installs npm 12.2.3, verified to bundle Undici 6.29.1 and brace-expansion 5.0.12. Node/npm are absent from the served Nginx image. |
| PostgreSQL 16.16 | 148 / 2 | 61 distinct CVEs across packages, including libxml2 CVE-2026-6653 without a Debian fixed version and Go CVE-2025-68121 in gosu. Retain private network exposure and the supported database major; no implicit distribution/data migration. |
| OpenBao 2.7.2 test server | 3 / 0 | go-jose/v3 and /v4 CVE-2026-116587 plus x/net CVE-2026-78661. No newer stable server image was available. |
| Vault Community 2.2.2 test server | 1 / 0 | go-jose/v3 CVE-2026-116587, with no fixed v3 version reported. |

The transit integrations use disposable dev-mode servers and synthetic root
credentials. Their JWT/HTML findings do not establish an affected transit
request path. None of these findings is suppressed. The older audit below
remains dated history; its versions and counts do not describe current images.

## Audit dated 2026-10-25

The audit used npm registry metadata and `npm audit`, Maven Central version and
dependency resolution, `gh` release/advisory queries, official lifecycle pages,
Docker image manifests, OSV batch queries, and Trivy 0.76.1 image scans.

### Frameworks, tools, and infrastructure

| Component | Selected version | Decision |
| --- | --- | --- |
| Quarkus | 3.40.1.1 | Latest LTS patch; includes the October emergency security fixes. Keep its platform libraries on this BOM. |
| Java | 25 LTS | Latest LTS line. Java 25.0.5+8 binaries are released, but the inspected official Temurin images still contain 25.0.4.1+1; see the upstream gap below. |
| Node.js | 24.22.1 | Latest LTS patch. Node 26.12.1 is Current on the audit date; its scheduled LTS transition is October 28, 2026. |
| npm | 12.2.1 | Latest stable, with no separate LTS line. Declared in `admin-ui/package.json`; Docker and CI install it before `npm ci`. |
| Maven | 3.10.0 | Latest stable. Builder uses `maven:3.10-eclipse-temurin-25`. |
| Nginx OSS | 1.31.8 | Latest released mainline. Nginx OSS has mainline/stable branches rather than the commercial Nginx Plus LTS program. |
| Alpine bootstrap | 3.24 / 3.24.3 | Latest stable branch/patch, used by `cert-init`. |
| PostgreSQL | 16.15 deployed; 18.6 available | Latest patch on the existing major. Every PostgreSQL major receives five years of support; there is no separate LTS branch. Version 18.6 requires a planned migration from the existing 16 data volume. |
| OpenBao test server | 2.7.1 | Latest published stable release; replaces an unpinned `latest` test image. |
| Vault Community test server | 2.2.1 | Latest stable Community release; replaces 1.19. Enterprise 1.19 LTS is a different edition. |

Build and release workflows keep Java 25 and Node 24 and enable `check-latest`
so cached tool installations do not silently retain older patches.
The frontend image applies available Alpine package upgrades during the build.
The upstream Pebble binary is retained. InboxBridge and Maven use direct
entrypoints; deleting this unused binary was not an application vulnerability
fix. Its scanner matches remain visible below.

Authoritative references:

- [Quarkus releases](https://quarkus.io/releases/) and [3.40.1.1 security release](https://quarkus.io/blog/quarkus-3-40-1-1-released/)
- [Node release schedule](https://github.com/nodejs/Release/blob/main/schedule.json) and [release index](https://nodejs.org/dist/index.json)
- [Temurin 25.0.5+8 release](https://github.com/adoptium/temurin25-binaries/releases/tag/jdk-25.0.5%2B8)
- [Nginx releases](https://nginx.org/news.html), [branch policy](https://docs.nginx.com/nginx/admin-guide/installing-nginx/installing-nginx-open-source/), and [security advisories](https://nginx.org/en/security_advisories.html)
- [Alpine lifecycle](https://alpinelinux.org/releases/) and [PostgreSQL version policy](https://www.postgresql.org/support/versioning/)
- [OpenBao releases](https://github.com/openbao/openbao/releases), [Vault releases](https://github.com/hashicorp/vault/releases), and [HashiCorp LTS policy](https://www.hashicorp.com/en/long-term-support)

### Frontend dependencies

`npm outdated --json` reports no outdated direct dependencies. The selected
frontend projects do not offer a separate applicable LTS line.

| Dependency | Version |
| --- | --- |
| react / react-dom | 19.3.1 |
| react-router-dom | 7.18.4 |
| recharts | 3.10.1 |
| vite | 8.3.5 |
| @vitejs/plugin-react | 6.1.2 |
| vitest / @vitest/coverage-v8 | 5.0.5 |
| jsdom | 30.1.3 |
| @testing-library/react | 16.3.3 |
| @testing-library/jest-dom | 7.0.1 |

Vite's [support policy](https://vite.dev/releases) identifies 8.3 as the current
regular-patch stream rather than an LTS release. The two browser-extension
packages have no external package dependencies.

### Backend dependencies and plugins

| Dependency | Version |
| --- | --- |
| Angus Mail | 2.0.5 |
| Commons Compress | 1.28.0 |
| WebAuthn server | 2.10.1 |
| ALTCHA | 2.1.1 |
| org.json | 20260814 |
| GreenMail JUnit integration | 2.1.14 |
| Testcontainers | 2.0.5 |
| Maven Compiler | 3.16.0 |
| Surefire / Failsafe | 3.6.0 |
| JaCoCo | 0.8.15 |

Testcontainers modules now use the `testcontainers-` artifact prefix and a shared
BOM; the PostgreSQL container uses its current package/API. Quarkus test modules
use the current `quarkus-junit` and `quarkus-junit-component` coordinates.
The [Quarkus migration guide](https://github.com/quarkusio/quarkus/wiki/Migration-Guide-3.31)
and [Testcontainers releases](https://github.com/testcontainers/testcontainers-java/releases)
document these renames.

Quarkus 4 beta and Angus Mail 2.1 milestone releases are excluded. REST Assured
6.3.0 is available separately, but the project keeps the Quarkus BOM's 6.0.1 to
preserve platform compatibility instead of independently overriding that test
stack. Other platform-managed dependencies follow the same rule.

### GitHub Actions

Actions are pinned to immutable commit SHAs verified from the stable releases
listed below, with version comments for Dependabot. These actions have no
separate LTS stream. The release-only Firefox signing tool is pinned to
`web-ext@10.8.0` rather than resolved through an unversioned `npx` invocation.

| Action release family | Latest release checked |
| --- | --- |
| actions/checkout@v7 | v7.0.1 |
| actions/setup-java@v6 | v6.1.0 |
| actions/setup-node@v7 | v7.1.0 |
| actions/configure-pages@v6 | v6.0.0 |
| actions/upload-pages-artifact@v5 | v5.0.0 |
| actions/deploy-pages@v5 | v5.0.1 |

### Security results and upstream gaps

- `npm audit` reports zero findings for the frontend dependency tree.
- OSV reports no advisories for the final 326 resolved backend dependency
  entries, including test dependencies. This check does not cover JRE binaries
  or build plugins' private dependency trees, and does not unpack libraries
  shaded into another dependency's jar.
- After updating Nginx/Alpine packages, Trivy reports no high/critical findings
  in the Nginx application runtime or Alpine bootstrap image. The Java runtime
  retains upstream Pebble and has four HIGH Go stdlib matches in that binary:
  CVE-2026-111943, CVE-2026-78667, CVE-2026-78669 and CVE-2026-97031. InboxBridge
  starts Java directly and does not execute Pebble. These remain inventory
  findings, not demonstrated reachable application vulnerabilities. The same
  binary is present in the upstream Maven image. Counts describe the inspected
  contents and advisory database on the audit date.
- The official Temurin 25 Docker tag still contains 25.0.4.1+1, despite the
  published 25.0.5+8 binary release. Both the Maven builder and application base
  share this upstream packaging gap. Retain Java 25 LTS and explicitly recheck
  the actual Java version when the official images are rebuilt; a current tag
  alone does not establish that the latest CPU patch is installed. CI asks
  setup-java for the latest available Java 25 patch directly.
- The upstream Node 24 image includes vulnerable npm dependencies. The project
  installs npm 12.2.1 independently; do not treat the upstream base image's
  package-manager inventory as the final build-stage inventory. The final
  frontend build stage still has one high match: npm 12.2.1 bundles Undici
  6.29.0, affected by CVE-2026-109869 (fixed in 6.29.1). No newer npm release was
  available in the registry. This is separate from the application's patched
  Undici 8.12.3 dependency and is not included in the served Nginx image.
- In addition to Pebble, the Maven build stage has four high matches across three CVEs:
  CVE-2026-54399 and CVE-2026-54428 in HttpCore 5.3.6 shaded into docker-java's
  transport jar, and two instances of CVE-2025-67030 in plugin-side Plexus
  Utils 3.0.24/3.6.0. Fixed upstream libraries exist, but the current tool/plugin
  or shaded artifact still bundles the older versions. These findings are not
  in the application runtime image and require upstream artifact updates or a
  separately validated dependency override; they are not silently suppressed.
- PostgreSQL 16's upstream Debian image has 88 high/critical package findings
  (43 distinct CVEs, including two critical matches). They include system
  utilities, libxml2, and Go dependencies embedded in `gosu`; they do not by
  themselves establish an exploitable InboxBridge path. The libxml2 match is
  CVE-2026-6653; Debian currently labels it a minor issue with no stable security
  update, despite the scanner's critical classification. See the
  [Debian tracker](https://security-tracker.debian.org/tracker/CVE-2026-6653).
  The other critical match is CVE-2025-68121 in the Go runtime embedded in the
  privilege-switching helper. Assess the affected code paths and available
  upstream rebuilds before changing the database distribution or major version.
- The latest OpenBao 2.7.1 test image has five high-severity package matches
  (four distinct CVEs) in its Go runtime and `golang.org/x/net`. No newer stable
  image was published in the checked release list. These disposable dev-mode
  test containers do not contain deployment credentials. The latest Vault
  Community 2.2.1 test image has no high/critical matches in this scan.

### Validation of the 2026-10-25 audit

The dependency refresh is validated with the complete Java 25 Maven test suite,
all packaged REST smoke tests, the full Node 24 frontend suite and production
build, both browser-extension suites, and the public-site generator check.
The final pass completed 749 backend tests, 34 packaged smoke tests, 655 frontend
tests, 81 Chromium tests, and 11 Firefox tests without failures or skips. The
public-site check passes. After fresh Compose deployment, frontend-proxied backend/database
health is `UP`, the main UI and `/remote` return HTTP 200 with local-CA TLS
verification, and `nginx -t` succeeds.
See [CONTRIBUTING.md](../CONTRIBUTING.md) for exact commands and the Compose/Bake
build fallback. Leave the rebuilt affected services running and check HTTPS
health using the local CA after deployment.

The subsequent [source security review](SECURITY_REVIEW.md) records application
findings, fixes, source-scan triage and additional security regression checks.
