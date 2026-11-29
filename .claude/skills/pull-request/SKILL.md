---
name: pull-request
description: "Writing pull request titles and descriptions, and writing review comments, for HookFerry. Use when preparing a pull request, summarising a finished task for review, or commenting on someone's changes."
---

# Pull requests

Keep pull requests small and reviewable: one task, or one part of a task, ideally under about 400 changed lines excluding generated files.

## Title

Conventional Commit format, because it becomes the squash commit on `main`:

`feat(ingestion): commit event and outbox before answering (S5)`

## Description

Fill in `.github/pull_request_template.md`:

- **What changed:** the behaviour, not a list of files.
- **Why:** the task ID and reason, linking the plan or ADR.
- **How it was tested:** commands run and their actual results, plus what was not verified.
- **Architecture and contract impact:** service boundaries, messages, APIs, schemas or the MF contract.
- **Migrations and rollback:** Flyway scripts and data changes, and how to roll back.
- **Screenshots:** for UI changes.
- **Risks and follow-ups.**

## Review comments

Start every comment with its kind:

| Prefix | Meaning | Blocks merge? |
| --- | --- | --- |
| `blocking:` | Correctness, security, data loss, contract break | Yes |
| `suggestion:` | A better approach worth considering | No; the author decides |
| `question:` | Something unclear | Answer before merging |
| `nit:` | Style or wording | No |

A good comment is specific, explains the impact and proposes a fix:

> blocking: `OutboxRelay.markDispatched` also runs on a negative confirm (`OutboxRelay.java:84`), so a nacked message is never republished. Mark the record dispatched only when `ack && returned == null`, and add a test for the nack path.

Avoid vague or personal comments such as "this is wrong" or "why would you do this?".

## Checklist before requesting review

- [ ] The description is complete and links the task.
- [ ] CI is green, or local results are reported if CI is not set up yet.
- [ ] Self-review done with the `review-checklist` skill.
- [ ] No secrets, generated files or unrelated changes.
- [ ] Docs, README or ADR updated where needed.
