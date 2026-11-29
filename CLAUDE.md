# HookFerry Backend: instructions for Claude Code

HookFerry is a self-hosted webhook reliability and testing gateway: durable ingestion, asynchronous delivery, retries, replay, inspection and failure simulation. It is a personal engineering and portfolio project built by one developer. A finished, working product comes first; every change must be explainable in a technical interview.

Approved sources of truth (28 Nov 2026). Never change their decisions silently:

- PRD: https://claude.ai/artifact/GigS4UDMyemnYLCacEMspq
- Architecture: https://claude.ai/artifact/L5pL5DWKgiYuwex9u1J1xR
- Implementation plan (task IDs S1–S14, M1-1 onwards): https://claude.ai/artifact/YSuCKmLLCY9PiXUsjMn8qS

## Architecture constraints

- Modules: `management-service`, `ingestion-service`, `delivery-service`, `bff-service` (M1-1), `discovery-server` (M1-11), and `contracts`. No other services or modules.
- Each service owns its PostgreSQL database and credentials. Never read or write another service's database.
- `contracts` holds only message records, exchange and queue names, JSON Schema and examples: no domain entities, no business logic, no Spring.
- Data access uses Spring `JdbcClient` with explicit SQL and Flyway migrations. No JPA or Hibernate.
- The webhook path never waits on another service, Keycloak, Eureka, Vault or telemetry. Ingestion commits the event and outbox record in one transaction before answering 200.
- Messaging: durable topology, persistent messages, publisher confirms and returns. Consumers acknowledge manually after commit and deduplicate on the Broker Message ID.
- Delivery schedules work in its own database, never holds a transaction or lock during an HTTP call, and recovers interrupted runs through leases. V1 runs one Delivery dispatcher.
- Guarantees are at-least-once. Never claim exactly-once or absolute reliability.
- Stack: Java 21; Spring Boot 4.2.0; Spring Cloud 2026.0.0 from M1-11; Maven multi-module with the Maven Wrapper; every version pinned in the parent POM.

## Skills: consult before the matching work

| Skill | Consult when |
| --- | --- |
| `git-workflow` | Creating, syncing or merging a branch; any history or remote operation |
| `commit-conventions` | Staging files or writing a commit message |
| `pull-request` | Preparing a PR or writing review comments |
| `clean-code` | Writing or refactoring any code |
| `backend-development` | Java, Spring, SQL, Flyway, RabbitMQ, configuration |
| `testing` | Writing tests, running suites, reporting results |
| `security` | Endpoints, authentication, outbound HTTP, logging, secrets, Docker, dependencies |
| `documentation` | README, ADRs, API or message contracts, Javadoc |
| `review-checklist` | Self-review before reporting any task as done |

## Conventions

- Java packages live under `io.github.dinhductai.hookferry.<service>` and are organised by feature.
- Commits follow Conventional Commits. Scopes: `management`, `ingestion`, `delivery`, `bff`, `discovery`, `contracts`, `deploy`, `build`, `ci`, `docs`.
- Branches are named like `feature/s5-durable-acceptance` or `chore/s1-backend-build-skeleton`, one task per branch (prefixes in the `git-workflow` skill).
- Code, comments, docs and commit messages are in English.
- No secrets in code, configuration, tests or commits. `.env` files and `deploy/secrets/` are git-ignored.
- Commands are written for Git Bash. In PowerShell, use `.\mvnw.cmd` and `curl.exe`. Docker's PostgreSQL is on host port 5433, because 5432 is taken locally.

## Task workflow

1. Read the task card in the implementation plan, then state its objective and the important decisions.
2. Create a branch from an up-to-date `main`.
3. Implement only the task's scope, in small steps.
4. Run the task's verification steps and `./mvnw verify`, and record the actual output.
5. Self-review with the `review-checklist` skill and fix the findings.
6. Report the files changed, the verification results (verified versus assumed), blockers and open issues.
7. Stop. Wait for the owner's review before starting the next task.

## Definition of Done

- The task's acceptance criteria and verification steps pass.
- `./mvnw verify` passes, including the Spotless formatting check (`./mvnw spotless:apply` fixes formatting).
- The self-review is done, and its findings are fixed or reported.
- The diff has no secrets, generated artifacts or unrelated changes.
- Docs are updated where behaviour, contracts, setup or decisions changed, with an ADR when a decision had alternatives.
- Actual results and remaining limitations have been reported to the owner.

## Approvals: ask first

| Action | Rule |
| --- | --- |
| Commit | On the task branch, after the owner has reviewed the task or asked for the commit |
| Push, open or merge a PR, delete a branch, rewrite history | Only with the owner's explicit approval |
| New dependency, plugin, tool or container image | Only after approval, then pinned |
| Architecture change, new module, new infrastructure | Only after approval, recorded in an ADR |
| Docker disk location, WSL or other system-wide settings | Never without separate approval |
