---
name: review-checklist
description: "How to review a HookFerry change and report findings by severity with file and line references. Use for the self-review before reporting a task as done, when the owner asks for a review, or when reviewing a pull request."
---

# Review checklist

Review the diff against the task card, the architecture rules in `CLAUDE.md`, and the stack skill (`backend-development` or `frontend-development`). Report real findings only; "No findings" is a valid result.

## What to check

1. **Correctness:** requirements met; edge cases (empty input, exact limits, duplicates, nulls, time zones); error paths.
2. **Security** (see the `security` skill): secrets; authorization by role or scope, not only authentication; injection; SSRF; XSS; CSRF; sensitive data in logs, responses or telemetry.
3. **Architecture boundaries:** no cross-service database access; contracts only in `contracts` or `api-client`; no new service, app, package or dependency without approval; Mini Apps never import each other.
4. **Transactions and concurrency:** explicit transaction boundaries; no transaction or lock held across a network call; races between workers; idempotency when messages repeat.
5. **Durability:** a webhook is acknowledged only after commit; an outbox record is marked dispatched only on a routed confirm; messages are acknowledged only after commit.
6. **Backward compatibility:** REST APIs, message `schemaVersion` and additive fields, Flyway migrations, the MF contract.
7. **Performance:** N+1 queries, unbounded queries or memory, missing indexes, blocking calls on hot paths. Raise these only with evidence.
8. **Tests:** right level, failure paths covered, deterministic.
9. **Maintainability:** the `clean-code` checklist.
10. **Documentation:** README, ADR, contracts and OpenAPI follow the change.

## Severity

| Severity | Meaning | Action |
| --- | --- | --- |
| Critical | Data loss, security hole, broken durability guarantee | Must fix |
| Major | Wrong behaviour, boundary violation, missing essential test | Must fix |
| Minor | Maintainability or clarity issue | Fix or justify |
| Nit | Style or wording | Optional |

## Finding format

```text
[Major] Outbox record marked dispatched on a negative confirm
ingestion-service/src/main/java/io/github/dinhductai/hookferry/ingestion/outbox/OutboxRelay.java:84
Impact: a nacked message is never republished, so an accepted event is never delivered.
Fix: mark dispatched only when ack && returned == null; add a test for the nack path.
```

## Rules

- Give a file and line for every finding.
- Explain the impact and propose a concrete fix.
- Separate verified problems from suspicions ("Unverified: may race when ...").
- Never invent issues to fill a report.
- Review tests as critically as production code.
