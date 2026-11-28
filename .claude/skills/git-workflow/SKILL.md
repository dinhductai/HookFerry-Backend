---
name: git-workflow
description: "Branching, syncing and merging rules for HookFerry (lightweight trunk-based development with short-lived branches). Use when creating a branch, updating a branch from main, preparing a merge, or before any git command that changes history or touches the remote."
---

# Git workflow

`main` is always releasable. Work happens on short-lived branches (hours to a few days), each holding one task, merged through a pull request.

## Branch names

`<type>/<task-id>-<short-description>`: lowercase and hyphenated, with the task ID when there is one.

| Prefix | For | Example |
| --- | --- | --- |
| `feature/` | New behaviour | `feature/s5-durable-acceptance` |
| `fix/` | Bug fixes | `fix/s6-returned-message-backoff` |
| `refactor/` | Behaviour-preserving changes | `refactor/delivery-claim-query` |
| `chore/` | Build, tooling, dependencies, CI | `chore/s1-maven-wrapper` |
| `docs/` | Documentation only | `docs/adr-0002-federation-spike` |

## Daily flow

1. Start from an up-to-date `main`: `git switch main && git pull --ff-only`
2. Branch: `git switch -c feature/s5-durable-acceptance`
3. Commit small, verified steps (see the `commit-conventions` skill).
4. Before review, update from `main`:
   - Branch never pushed: `git fetch origin && git rebase origin/main`
   - Branch already pushed: `git fetch origin && git merge origin/main`. This needs no force-push.
5. Push and open a pull request only after the owner approves (see the `pull-request` skill).
6. Merge with **squash merge**; the PR title becomes the Conventional Commit on `main`.

## Rules

- No feature work directly on `main`. The initial repository setup was the only exception.
- Never run `push --force`, `push --force-with-lease`, `reset --hard` on a shared branch, `commit --amend` on a pushed commit, or delete any branch (local or remote) without explicit approval.
- Never push without explicit approval.
- One task per branch. Unrelated fixes get their own branch.
- Resolve conflicts by understanding both sides; never drop a change just to make a merge succeed.
- Merge only when CI is green.

## Checklist before asking to push or merge

- [ ] The branch name follows the pattern and includes the task ID.
- [ ] The branch is up to date with `origin/main`, and the build and tests pass locally.
- [ ] `git status` is clean, with no stray or local files.
- [ ] `git log --oneline origin/main..HEAD` shows only this task's commits.
