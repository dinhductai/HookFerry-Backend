---
name: documentation
description: "Documentation-as-code conventions for HookFerry: READMEs, ADRs, API and message contracts, Javadoc and TSDoc. Use when a change affects setup, behaviour, contracts or decisions, or when writing an architecture decision record."
---

# Documentation

Docs live in the repository and change in the same pull request as the behaviour they describe. Write in English: plain, precise, and only as long as needed.

## What to update when

| Change | Update |
| --- | --- |
| Setup, commands, ports, environment variables | `README.md` and `.env.example` |
| REST API | OpenAPI (springdoc annotations) and the generated API types |
| Message contract | `contracts`: record, JSON Schema, example JSON |
| Architecture decision, new dependency, rejected alternative | An ADR in `docs/adr/` |
| Operational behaviour (recovery, limits, runbooks) | `README.md` or `docs/` |

## README structure

Purpose (two or three lines) · Prerequisites with versions · Quick start: commands to copy, with the expected result · Configuration table · Development: build, test, run one module · Troubleshooting · Links to the plan, architecture and ADRs.

## Architecture decision records

- File: `docs/adr/NNNN-kebab-case-title.md`, numbered sequentially, copied from `docs/adr/0000-adr-template.md`.
- Write one when a decision has real alternatives or trade-offs, for example JdbcClient instead of JPA, classic queues, or the federation spike result.
- Status moves Proposed → Accepted (owner approved) → Superseded by NNNN. Never rewrite an accepted ADR; supersede it.
- Keep it to about one page: context, decision, alternatives, consequences.

## Code documentation

- Javadoc or TSDoc for public contracts, invariants and non-obvious behaviour; not for getters or self-explanatory methods.
- State units, nullability, transaction or threading expectations, and failure behaviour.

```java
/** Marks the record dispatched. Call only after a positive publisher confirm for a message that was not returned. */
```

- OpenAPI: a summary and the error responses for each endpoint, with examples for request and response bodies.

## Checklist

- [ ] Every command in the docs was actually run and works.
- [ ] No secrets, internal hostnames or personal data in examples.
- [ ] Links resolve, and versions match the build files.
