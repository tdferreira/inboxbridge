---
name: inboxbridge-mailflow-safety
description: Use when changing polling, IMAP/POP3 handling, destination imports, OAuth mailbox flows, deduplication, or live poll controls in InboxBridge. Focuses on the project's highest-risk mailflow, isolation, and security invariants.
---

# InboxBridge Mailflow Safety

Load [`docs/ARCHITECTURE.md`](../../../docs/ARCHITECTURE.md) and the relevant mail/polling sections of [`CONTEXT.md`](../../../CONTEXT.md) before editing.

## High-risk invariants

- A source mailbox must stay bound to its own resolved destination mailbox, even during broad multi-user runs.
- Dedupe and checkpoint continuity must remain stable across source-message identity, destination mailbox identity, and raw MIME hashing behavior.
- Match by source account and protocol key (IMAP folder + UIDVALIDITY + UID or POP3 UIDL) or exact original MIME SHA-256, scoped to the destination mailbox. Use the hash for fallback source keys. Treat Message-ID only as metadata, including in startup reconciliation.
- Exercise reused headers with different bodies and attachments, sanitized originals, failed writes, replay and cleanup. Only a matching raw hash on an unsanitized import can authorize duplicate cleanup. Keep these cases in the CI and release mail regression checks.
- UI-managed secrets and OAuth tokens must remain encrypted at rest. Browser OAuth exchange must fail hard when secure storage is unavailable.
- Env-managed source accounts stay read-only and separate from DB-managed account mutation paths.
- POP3 must not gain IMAP-only source-side actions such as move or flag changes.
- Multi-folder IMAP behavior and per-folder checkpoint/IDLE state must remain coherent; source-side IMAP follow-up actions need to act against the message’s real source folder rather than assuming a single primary folder.
- Admin/operator visibility is now part of mailflow safety too: if polling, checkpoint, throttle, or IMAP IDLE behavior changes, keep the diagnostics payload, alert derivation, and source-detail UI truthful so troubleshooting does not regress back to “inspect the database”.
- Live polling state is authoritative per source row. Several sources may be `RUNNING` concurrently, and control actions must continue to honor pause/resume/stop/retry/reprioritize semantics.

## Change strategy

- Prefer focused, surgical edits. Mailflow regressions are expensive.
- When changing worker flow, cancellation, or live status, reason about concurrency and cleanup, not only the happy path.
- Keep `/remote` and the main UI behavior aligned where they intentionally share the same live polling model.
- Re-read the affected tests before editing so the existing invariants stay visible while you work.

## Validation

- Prefer targeted backend tests for the touched services first.
- Run `mvn -q test` when the change meaningfully affects polling, mailbox import, auth, or persistence.
- Use Docker Compose for final manual verification when runnable services were touched.

## Useful anchors

- Architecture: [`docs/ARCHITECTURE.md`](../../../docs/ARCHITECTURE.md)
- Product/runtime memory: [`CONTEXT.md`](../../../CONTEXT.md)
- Operator setup: [`docs/SETUP.md`](../../../docs/SETUP.md), [`docs/OAUTH_SETUP.md`](../../../docs/OAUTH_SETUP.md)

Preserve atomic pending reservations and discovery cursors. Test UID 1,
UIDVALIDITY rollover, POP3 UIDL reordering, incomplete reads, selective expunge
and retry after restart. Validate the saved OAuth owner and endpoint before
looking up credentials. Exercise shared login pauses across folders and polling.
