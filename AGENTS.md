# AGENTS

Standing instructions for future agents working in this repository.

## Workflow rules

- Do not read `.env` unless the user explicitly asks for it.
- Treat [CONTEXT.md](CONTEXT.md) as the source of truth for cross-chat memory in this repository, and keep it up to date when meaningful behavior, architecture, validation expectations, or runtime constraints change.
- Keep documentation current whenever behavior, UI copy, setup flow, architecture, workflow expectations, or runtime constraints change.
- Keep the root [README.md](README.md) focused on presenting the project to the broader open-source community: what InboxBridge is, who it is for, its main capabilities and limits, how to run it, how to configure it, and where to find deeper docs. Avoid turning the root README into a repository-administration, GitHub-settings, or workflow-operations guide unless that information is directly relevant to normal users or contributors.
- Maintain each project skill once in [`.agents/skills`](.agents/skills). Keep it current when product behavior, architecture, validation or workflow changes. Update the [skill index](#shared-skills) when adding, renaming or removing a skill.
- Document code properly. New or changed code should include clear, maintainable naming and any concise comments needed to explain non-obvious behavior, invariants, or tricky control flow.
- Add or update tests for every behavior change, aiming for the highest practical regression coverage for the affected area rather than minimal happy-path coverage.
- For any feature or bug fix that impacts communication with an email server, mailbox polling, mailbox import, deduplication, folder handling, or other protocol-facing behavior, include integration coverage with `greenmail-junit5` in addition to any narrower unit tests.
- Always finish with the stack ready for manual testing whenever feasible.
- When the task touches one or more runnable applications or services, finish by running the appropriate `docker compose` command to force a fresh deployment of every application or service affected by the changes, unless the user explicitly asks not to or the environment makes that impossible.
- Prefer minimal, focused changes that preserve the existing architecture and style.
- Always provide a ready-to-use semantic commit message for committing all uncommitted changes currently present in the repository, not just the changes made during the current task.
- The proposed commit message must include:
- A semantic commit subject line.
- A detailed commit body summarizing the relevant changes introduced across all current uncommitted changes.
- Enough detail that a teammate can understand the overall scope of the pending commit without re-reading the diff.
- Credit the reporter of every reported issue in the fix documentation and in the proposed and actual commit message. Use a `Reported-by: @handle` trailer for each reporter, respect requests for anonymity and keep private contact details out of Git.

## AI agent routing

Start here. Load only the skills and documents relevant to the task. If your
tool doesn't discover a skill, open its linked `SKILL.md` and follow it as
Markdown. If several paths expose the same skill, use it once.

### Shared skills

| When to use it | Skill |
| --- | --- |
| Starting any task. For broad or unclear work, also read [README.md](README.md) and [CONTEXT.md](CONTEXT.md). | [`inboxbridge-worktree-guardrails`](.agents/skills/inboxbridge-worktree-guardrails/SKILL.md) |
| Changing the backend, persistence, auth, OAuth, polling or REST. Read [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). | [`inboxbridge-backend-change`](.agents/skills/inboxbridge-backend-change/SKILL.md) |
| Designing, reviewing or refactoring Quarkus services and tests | [`inboxbridge-quarkus-best-practices`](.agents/skills/inboxbridge-quarkus-best-practices/SKILL.md) |
| Changing the admin UI, `/remote`, translations or layout. Read [admin-ui/README.md](admin-ui/README.md). | [`inboxbridge-admin-ui-change`](.agents/skills/inboxbridge-admin-ui-change/SKILL.md) |
| Designing or refactoring React components, hooks, state or styles | [`inboxbridge-react-best-practices`](.agents/skills/inboxbridge-react-best-practices/SKILL.md) |
| Working on Chromium, Firefox or Safari extensions | [`inboxbridge-browser-extension-best-practices`](.agents/skills/inboxbridge-browser-extension-best-practices/SKILL.md) |
| Changing polling, import, deduplication, live controls or source/destination isolation | [`inboxbridge-mailflow-safety`](.agents/skills/inboxbridge-mailflow-safety/SKILL.md) |
| Validating changes, preparing a PR or handing off work. Follow the commit rules above and consult [CONTRIBUTING.md](CONTRIBUTING.md) as needed. | [`inboxbridge-validation-release`](.agents/skills/inboxbridge-validation-release/SKILL.md) |
| Only when the user explicitly requests stronger pushback or a devil's advocate review | [`inboxbridge-high-skepticism-mode`](.agents/skills/inboxbridge-high-skepticism-mode/SKILL.md) |

For mailflow changes, re-read the polling sections in [CONTEXT.md](CONTEXT.md)
and [docs/ARCHITECTURE.md](docs/ARCHITECTURE.md). Preserve mailbox-to-destination
isolation and encrypted secret handling.

For setup, OAuth callbacks, TLS, hostnames, passkeys or operator bootstrap,
also read [docs/SETUP.md](docs/SETUP.md), [docs/OAUTH_SETUP.md](docs/OAUTH_SETUP.md)
and [docs/TRUST_LOCAL_CA.md](docs/TRUST_LOCAL_CA.md).

## Interaction modes

Default agent behavior in this repository should be direct, honest, and willing
to challenge weak reasoning instead of agreeing reflexively.

Baseline expectations:

- do not agree by default
- test assumptions before endorsing an idea
- point out weak logic, blind spots, and missing constraints early
- keep praise specific and evidence-based instead of automatic
- when something will not work, say so clearly and early

## Security rules

- Repository privacy: never commit operator-specific home paths, real private hostnames, personal contact details, local account counts, mailbox incident histories, environment files, credentials or image metadata. Use relative links and reserved example data. Preserve public project ownership/attribution and explicit synthetic test fixtures. Run the tracked-file privacy and secret checks before committing; published history requires separate review before rewriting.
- Dependency policy: prefer the latest patched LTS release when the dependency's current distribution offers an LTS line. Check published security advisories before selecting it. If the latest LTS patch has a major applicable security flaw, use the latest stable release that resolves it instead. For dependencies without an applicable LTS offering, prefer the latest compatible stable release. Review frontend, backend, GitHub Actions, build/runtime images, and integration-test images; keep platform-managed libraries aligned with the selected framework BOM. Do not switch editions or perform database/data-volume migrations implicitly as part of a version bump.
- This project aims for the maximum practical security standards that make sense in its context. Agents should prefer the more secure design when choosing between implementation options, especially around authentication, authorization, mailbox access, session handling, network exposure, secret storage, encryption at rest, and browser/server trust boundaries.
- Treat secure encrypted token storage as the default path for UI-managed secrets.
- Do not introduce fallback behavior that weakens secure-storage guarantees when the product now requires a hard failure.
- Preserve or improve encryption-at-rest handling for passwords, refresh tokens, and other sensitive values.

## Architecture rules and definitions

- Check specific documentation in [docs](docs).

## Product rules

- Check specific documentation: [README.md](README.md) and [CONTEXT.md](CONTEXT.md).

## UI rules

- Check specific documentation: [README.md](admin-ui/README.md).

## Validation rules

- Run relevant tests after changes.
- If Docker is the reliable local execution path, use it to build and prepare the app for manual verification.

## Container-only local development

- Use `./scripts/dev` for local builds, tests and services; see `dev/README.md`.
- Do not install Java, Maven, Node, npm or project dependencies on the macOS host.
- Never read `.dev-local/encryption-key` or print resolved Compose configuration.
- Development stack uses its own volumes, loopback ports and synthetic data; do not reuse NAS secrets or databases.
- For concurrent worktrees choose distinct `DEV_PORT` values; project names are isolated automatically.
