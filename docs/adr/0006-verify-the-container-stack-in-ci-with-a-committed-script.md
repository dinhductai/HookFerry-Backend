# 0006. Verify the container stack in CI with a committed script

- **Status:** Accepted on 2026-12-05, after the owner's independent review of S14 (PR #16, merged as `9dc9b74`).
- **Date:** 2026-12-04
- **Deciders:** project owner
- **Related:** S14; TD-6, TD-8, TD-10, TD-41, TD-48, TD-49, TD-53, TD-55, TD-56; [ADR 0005](0005-containers-and-the-nginx-edge.md); [`docs/walking-skeleton.md`](../walking-skeleton.md)

## Context

Until S14, CI ran `./mvnw verify` only. Everything that needs the whole stack was checked by hand, with scripts kept outside the repository (TD-10):
- database isolation and persistence (TD-8);
- the PostgreSQL init script on a Linux checkout (TD-6);
- RabbitMQ on new and existing volumes (TD-41);
- the edge's routing and logs (TD-53).

So a change to a Compose file, a Dockerfile, the init script or the edge could break any of these unnoticed. Linux had never been checked: Docker Desktop refuses its CLI inside its own WSL distribution, and another distribution is a system-wide change.

The S14 card asks for the 15 demonstration steps in one run, and for durable acceptance shown across outages. The owner's requirements of 4 Dec 2026 add:
- secrets that are never printed;
- runs that touch only what they create and refuse to share ports or a subnet;
- bounded polling;
- identifiers checked in the stored data, not only in answers;
- honest limits on what CI shows.

## Decision

Commit one verification script, `deploy/verify/verify_stack.py` with its package `stackcheck/` (Python 3.10 or later, standard library only), and run it in a second CI job, `stack`, on every pull request and every push to `main`.

**One run:**
- builds every image: the three services from the checkout; the Shell and Operations from the HookFerry-Frontend revision pinned in `deploy/verify/frontend-revision`;
- starts them in its own Compose project, `hookferry-verify-<run ID>`, with generated secrets;
- runs five phases: infrastructure, the demonstration flow, the edge, outages and persistence;
- removes what it created, and checks that nothing else changed.

**Ownership:**
- Every container, volume, network and built image carries the label `io.github.dinhductai.hookferry.verify=<run ID>`.
- Cleanup removes only what carries that label, and an image only by the run's own tag. `docker compose down` runs only when everything in the run's Compose project carries the label.
- The process working on a run holds an operating-system lock that `cleanup` must take first, so a run that is still working is never cleaned up under it.
- Snapshots before and after prove that everything else is unchanged.
- Lock files, one per port and one for the subnet, make a second run on the same ones refuse before it creates anything.

**Secrets:**
- They reach Compose through a temporary env file (mode 0600) and containers through `-e NAME`, never through an argument.
- Every printed line, log and evidence file is scanned for them, raw and encoded.

**Image pins:**
- Dependabot proposes Docker and Compose image updates, each reviewed and merged by hand.
- `verify_stack.py pins` fails while a Testcontainers digest differs from Compose's, so such a pull request also updates the Java tests.

**Browser rendering** of steps 14 and 15 is checked by hand. CI checks only the files and API answers the dashboard is built from.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Bash with curl and jq | No new language | curl cannot send the malformed requests the edge checks need; fragile quoting; hard to unit-test | The edge checks need raw sockets |
| A Java end-to-end module with Testcontainers | One language | A new module (CLAUDE.md allows none); Compose files tested through a second description of the stack | Not the files an install runs |
| Playwright for steps 14 and 15 | Rendering checked automatically | A new dependency, with browsers in CI | Not approved for S14; manual screenshots instead |
| A Linux distribution in WSL for local runs | Linux evidence before a push | A system-wide change on the owner's machine | The CI runner is Linux already |
| The frontend's `main` branch in CI | Always current | A frontend change can break backend CI with no backend change | A pinned SHA, moved in a reviewed change |

## Consequences

- **Positive:**
  - Isolation, persistence, the init script, RabbitMQ's volumes, routing, logs and durable acceptance are checked on Linux at every change (TD-6, TD-8, TD-10, TD-41, TD-53).
  - A subnet collision is refused before anything is created (TD-49).
  - Image updates arrive as reviewed pull requests (TD-48).
  - The checks are code, reviewed and unit-tested like the services.
- **Trade-offs accepted:**
  - Python 3.10 or later is a new tool for contributors. The script needs nothing newer, and 3.10 is the system `python3` of Ubuntu 22.04. Python 3.10 itself reached its upstream end of life on 1 Oct 2026, so it gets no more security fixes from python.org (TD-56).
  - CI uses the runners' own `python3` and installs nothing: 3.12 on ubuntu-24.04 runs the stack; a second job, `python-minimum`, runs the script's unit tests and `pins` on ubuntu-22.04's 3.10.
  - The job builds five images and runs the stack, so CI takes longer than `./mvnw verify` alone.
  - Browser rendering is checked by hand, on Windows only.
  - A frontend change that breaks the stack is noticed only when the pin moves.
- **Risks and follow-ups:**
  - Dependabot's handling of rebuilt tags, of `docker-compose.dev.yml` and of the image tags' suffixes is unconfirmed until its first pull requests ([`quality-tooling.md`](../engineering/quality-tooling.md)). TD-48 stays mitigated until then.
  - The Dockerfiles' `# syntax=docker/dockerfile:1` line names a BuildKit frontend image by a moving tag (TD-55).
  - GitHub stops supporting the ubuntu-22.04 runner on 17 Apr 2027; the 3.10 job then needs another way to get Python 3.10, or a higher minimum (TD-56).
  - macOS and arm64 stay unverified (TD-7).

## Verification

- **Unit tests** of the script, on the minimum Python version in CI.
- **The `stack` job** on the S14 pull request and every later one.
- **Two local runs** on a fresh clone, plus the manual browser check, recorded in [`docs/walking-skeleton.md`](../walking-skeleton.md).
- **Review this ADR** once the first Dependabot image pull requests have run through the job.
