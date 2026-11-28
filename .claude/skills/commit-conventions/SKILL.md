---
name: commit-conventions
description: "Conventional Commits format and commit hygiene for HookFerry. Use whenever staging files, writing or amending a commit message, or reviewing commits before a push."
---

# Commit conventions

## Format

```text
<type>(<scope>): <description>

<body: what changed and why, wrapped at 72 characters>

<footer: Refs: S5 | BREAKING CHANGE: ...>
```

- **type:** `feat`, `fix`, `refactor`, `perf`, `test`, `docs`, `build`, `ci`, `chore` or `revert`.
- **scope:** a module or area listed in `CLAUDE.md`, such as `ingestion`, `contracts` or `deploy`.
- **description:** imperative mood, lower case, no final period, at most 72 characters.
- **body:** explain *why* when it isn't obvious; mention trade-offs and follow-ups.
- **footer:** the task reference (`Refs: S5`); `BREAKING CHANGE:` for incompatible API, message or schema changes.

Good:

```text
feat(ingestion): commit event and outbox record before acknowledging

The 200 response is sent only after both rows commit in one
transaction, so an acknowledged webhook cannot be lost before relay.

Refs: S5
```

```text
fix(delivery): release the lease when the outcome write fails
test(contracts): add event.accepted v1 example fixture
chore(build): pin maven wrapper to 3.9.16
docs(adr): record the federation spike results
```

Bad: `update`, `fix stuff`, `WIP`, `Added the new feature.`

## Atomic commits

- One logical change per commit, and the build and its tests pass at that commit.
- Code, tests and docs for the same change go in the same commit.
- Pure formatting or renaming goes in its own commit.
- Never knowingly commit broken code.

## Before every commit

1. Run `git status` and check that no unrelated, generated or local files are included (`target/`, `dist/`, `node_modules/`, `.env`, IDE files).
2. Run `git diff --staged` and read every line.
3. Check for secrets: tokens, passwords, keys, real webhook URLs, `.env` content.
4. Run the relevant build and tests (see the `testing` skill).
5. Commit with a message in the format above.

## Never

- Commit secrets or credentials. If it happens, tell the owner immediately; the secret must be rotated, because history keeps it.
- Use `git add .` without reviewing what it stages.
- Commit build output, coverage reports, or lockfile changes the task didn't cause.
- Skip hooks with `--no-verify`, or rewrite pushed history.

AI-assisted commits keep their `Co-Authored-By:` trailer.
