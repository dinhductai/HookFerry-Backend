# HookFerry Backend

An open-source, self-hostable webhook gateway for reliable event delivery, monitoring, debugging, automatic retries, replay, and failure simulation.

This repository holds the Java services. The dashboard lives in [HookFerry-Frontend](https://github.com/dinhductai/HookFerry-Frontend).

## Modules

| Module | Port | Purpose |
| --- | --- | --- |
| `management-service` | 8091 | Owns endpoint configuration and serves it to the other services |
| `ingestion-service` | 8092 | Accepts webhooks durably and publishes them through the outbox |
| `delivery-service` | 8093 | Delivers accepted events to their destinations, with retries and crash recovery |
| `contracts` | — | Message records and names shared by the services; no Spring, no business logic |

The services are walking-skeleton applications for now: each starts, reports its health and adds a correlation ID to every request. Features arrive task by task (S2 onwards).

## Prerequisites

- JDK 21 (for example Eclipse Temurin 21). Maven does not need to be installed: the Maven Wrapper downloads Maven 3.9.16 and checks its SHA-256.

## Build and test

```bash
./mvnw verify                              # compile, run all tests, check formatting
./mvnw -pl delivery-service -am verify     # one service and the modules it depends on
./mvnw spotless:apply                      # format the Java code (Palantir Java Format)
```

In PowerShell, use `.\mvnw.cmd` instead of `./mvnw`.

## Run a service

```bash
./mvnw install -DskipTests                       # once, and again after changing contracts
./mvnw -pl management-service spring-boot:run
curl http://127.0.0.1:8091/actuator/health       # {"groups":["liveness","readiness"],"status":"UP"}
```

Use `ingestion-service` on 8092 or `delivery-service` on 8093 the same way. In PowerShell, use `curl.exe`. `spring-boot:run` reads `contracts` from the local Maven repository, which is why `install` comes first; it cannot be combined with `-am`.

- The services listen on `127.0.0.1` only, because they have no authentication yet (it arrives in M1-4). Set `SERVER_ADDRESS` to change this, as the containers will in S13.
- Only the `health` Actuator endpoint is exposed.
- Logs are JSON lines in Elastic Common Schema. Every request gets an `X-Correlation-ID`: a caller's value is kept if it is 1 to 64 letters, digits, `-` or `_`, and a UUID is generated otherwise. The ID is returned in the response header and logged as `correlationId`.

## Continuous integration

GitHub Actions runs `./mvnw verify` on every pull request and every push to `main` (`.github/workflows/ci.yml`).

## Contributing

Engineering conventions are in [`CLAUDE.md`](CLAUDE.md) and [`.claude/skills/`](.claude/skills); tooling decisions are in [`docs/engineering/quality-tooling.md`](docs/engineering/quality-tooling.md).
