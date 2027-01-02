---
name: inboxbridge-validation-release
description: Use when finishing InboxBridge work, validating a change, preparing a PR, or summarizing the current worktree for handoff. Focuses on the repository's required validation path, Docker readiness, and commit-message expectations.
---

# InboxBridge Validation And Release

Use this skill near the end of a task or when asked for release, PR, review, or handoff help.

## Validation ladder

1. Run the smallest relevant automated checks first.
2. Backend changes: `mvn -q test` or a narrower `-Dtest=...` pass before the full suite when appropriate.
3. Frontend changes: `cd admin-ui && npm run test:run` and `cd admin-ui && npm run build`.
4. For focused `PillboxInput`, App live-event, or other frontend regression work, run the narrow Vitest target first, then the full `cd admin-ui && npm run test:run` before handoff.
5. Public GitHub Pages site changes: `node site/test-config-generator.mjs` to catch locale/catalog drift and public-site markup regressions.
6. If runnable services were touched, finish with `docker compose up --build -d` unless the user explicitly asked not to or the environment blocks it.
7. Leave the stack ready for a human to open `https://localhost:3000` and `https://localhost:3000/remote`.

For dependency refreshes or an explicit request to run all tests, use Java 25
and `mvn -q -Dit.test='*QuarkusIT' verify` so packaged runtime checks run too.
Docker must be available for the PostgreSQL, OpenBao, and Vault integrations;
run backend builds sequentially because they share `target/quarkus-app`.
Use current Node 26 LTS (26.15.1 as of 2026-12-28, with jsdom 31), run the full frontend
suite and build, and exercise `npm run test:coverage` when updating Vitest or
its coverage provider. Also run both browser-extension suites with
`npm --prefix browser-extensions/chromium test` and
`npm --prefix browser-extensions/firefox test`, plus the public-site generator
check. Compose image builds install with `npm ci` but do not run frontend
tests unless `RUN_TESTS=true` is explicitly enabled.
If a recent Compose/Bake version rejects the existing host build network, use
the explicit `--allow=network.host` Bake path in `CONTRIBUTING.md`, then recreate
the affected services with Compose.

Dependency audits must also check advisory applicability and image contents,
including build tools and integration-test images. A floating tag can contain
older runtimes or package-manager dependencies. The frontend's npm version is
declared by `packageManager` in `admin-ui/package.json`; Docker and CI install
that version before `npm ci`. Record dated findings and unresolved upstream
gaps in `docs/DEPENDENCIES.md`, without treating scanner severity alone as proof
that a deployed request path is exploitable.

## What to report back

- What changed
- What tests or builds were run
- Any gaps, blockers, or environment limits
- A ready-to-use semantic commit message that covers all current uncommitted changes in the repo

## Commit message rule

The proposed commit message must include:

- a semantic subject line
- a detailed body
- enough scope that a teammate can understand the whole pending commit without rereading the diff
- a `Reported-by: @handle` trailer for each reporter of a fixed issue. Match the credit in the fix documentation and respect requests for anonymity.

## Supporting docs

- Contributor expectations: [`CONTRIBUTING.md`](../../../CONTRIBUTING.md)
- Repo memory and validation notes: [`CONTEXT.md`](../../../CONTEXT.md)
- Workflow rules: [`AGENTS.md`](../../../AGENTS.md)
- Public-site validation target: [`site/test-config-generator.mjs`](../../../site/test-config-generator.mjs)

## Runtime security checks

Run `python3 scripts/security/test-workflows.py` for workflow changes,
`sh scripts/security/test-cert-init.sh` for bootstrap/mount changes, and
`python3 scripts/security/test-runtime.py` after local deployment when changing
the ingress/auth/container boundary. The public URL remains localhost:3000;
backend 8443 is internal. Fresh `.env.example` installs explicitly bind the
frontend to loopback; existing deployments without the bind variable retain
the prior LAN/tailnet reachability. Run `test-compose-ports.py` for ingress
changes and `test-runtime.py --base-url https://OPERATOR_HOST:3000` against the
actual operator URL as well as localhost.
Certificate bootstrap must precede the unprivileged services so separate leaf
mounts have correct permissions. Preserve CA-key isolation. The scanner and
remaining findings are documented in `docs/SECURITY_REVIEW.md` and
`docs/DEPENDENCIES.md`; never report zero vulnerabilities from a clean scan.

Fresh CAs need critical signing Key Usage and a zero path length. Keep strict
server-chain and hostname checks in `scripts/security/test-cert-init.sh`. A
legacy CA can fail strict client checks. Preserve existing CA pairs and avoid
disabling verification or rotating operator trust automatically.

For the container-only local path use `./scripts/dev test-backend`,
`./scripts/dev test-frontend`, `./scripts/dev build` and `./scripts/dev up`.
This replaces host Maven/npm commands and the production Compose invocation.
Report browser CA trust and real mailflow checks separately from automated tests.

Keep patched Eclipse Temurin 25.0.5.1+2 or later on Java 25. Verify the
effective versions on amd64 and arm64 when changing multi-platform pins.
CI and both release smoke modes use `scripts/security/check-java-runtime.py`.
After a fresh development deployment run `./scripts/dev security-post-quantum`
to check verified hybrid and classical TLS. For backup changes also run
`./scripts/dev frontend node --test ../scripts/backup/decrypt-config-backup.test.mjs`.
Review scanner findings against [the dependency audit](../../../docs/DEPENDENCIES.md).

IMAP IDLE changes require both narrow renewal/concurrency tests and GreenMail
coverage of DONE/NOOP, reconnect catch-up and safety import without notification.
For silent-session regressions, keep TCP open and suppress server responses,
then check bounded reconnect and real destination delivery exactly once. Include
real PostgreSQL/CDI scheduler workers and verify no transaction spans mailbox I/O.
Production renewal has a 1-minute minimum and safety a 24-hour maximum; accelerate
protocol tests only via the protected execution-interval seam.
Run `python3 scripts/validation/changed-coverage.py --run` sequentially for disjoint
unit/integration reports, then `--base <review-base>` for added-line metrics after
frontend coverage. Add `--check` to require full added executable unit and frontend
line/branch coverage. Assert final SSE source states on early-return races.
Stage new source files before the diff-based report. Keep CDI,
GreenMail and database execution separate from unit-only coverage claims.
Accelerated local tests do not establish provider-specific long-duration behavior.

For release-workflow or image publication changes, run
`python3 scripts/release/test-images.py` and the workflow security checks.
Use the same tested runtime-only context for amd64 smoke checks and amd64/arm64
publication. Source/fork registry names must be derived from the repository,
and manual release runs must check out the validated tag. Package visibility
and real operator mailflow remain separate checks.

When release ingress changes, run both smoke-images.sh (default TLS) and
smoke-proxy-images.sh (explicit TLS_ENABLED=false) against the same image pair.
Missing certificates must never trigger an implicit downgrade. The HTTP test
retains the existing Compose Java command, JDBC/HTTP settings, private ports
and read-only non-root filesystem; use synthetic data only.
Both smokes run the browser permissions check from `scripts/security/test-runtime.py`.
Keep geolocation first-party only on the SPA document and disabled on API
responses and assets. For manual checks use a synthetic position and verify
both consent and refusal on the dashboard and `/remote`.

Both CI and release must run scripts/validation/check-mail-regressions.py
against fresh Surefire reports after verification. Keep required methods in
sync with the regression suite. Missing or skipped cases must fail the gate.
