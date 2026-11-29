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

## Local infrastructure

PostgreSQL, RabbitMQ and a test destination for deliveries (WireMock) run in Docker Compose. Every port listens on `127.0.0.1` only. The services do not use them yet; they connect from S3 onwards.

| Container | On this machine | What it holds |
| --- | --- | --- |
| `postgres` | `127.0.0.1:5433` | Databases `hookferry_management`, `hookferry_ingestion` and `hookferry_delivery`, owned by `management_svc`, `ingestion_svc` and `delivery_svc`. Each login can open only its own database |
| `rabbitmq` | `127.0.0.1:5672` (AMQP), <http://127.0.0.1:15672> (management UI) | Virtual host `hookferry`. Exchanges and queues are declared by the services (S6, S7) |
| `test-destination` | <http://127.0.0.1:8099> | `POST /hook` answers 200; `/__admin/requests` lists what it received |

Prerequisite: Docker Desktop running.

### 1. Create `deploy/.env` once

`deploy/.env` holds the secrets and is git-ignored. In Git Bash, from the repository root (Git for Windows includes `openssl`):

```bash
cd deploy
[ -e .env ] || while IFS= read -r line; do
  case "$line" in
    [A-Z]*=) printf '%s%s\n' "$line" "$(openssl rand -hex 24)" ;;
    *)       printf '%s\n' "$line" ;;
  esac
done < .env.example > .env
cd ..
```

- It copies `.env.example` and fills every empty value with a random secret.
- It never overwrites an existing `deploy/.env`. PostgreSQL and RabbitMQ keep the credentials they were initialised with, so a new `.env` would lock the services out of the existing data.
- Never paste `deploy/.env` into an issue, a log or a chat.

### 2. Run it

From the repository root:

```bash
# Start, and wait until every container is healthy
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml up -d --wait

# Status, and one container's logs
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml ps
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml logs -f rabbitmq

# Check the files and deploy/.env without printing any secret
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml config --quiet

# Stop and remove the containers; the data stays in the volumes
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml down
```

- Compose reads `deploy/.env` automatically, because it sits next to the first Compose file. A missing or empty value stops Compose with an error that names the variable.
- `config` without `--quiet`, and `docker inspect`, print the secrets in plain text.
- **Reset, which deletes every stored event and message:** `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml down -v` removes the volumes `hookferry_postgres-data` and `hookferry_rabbitmq-data`. Only then do PostgreSQL (through `deploy/postgres/init/`) and RabbitMQ take new credentials from `deploy/.env`.

### 3. Connect

- PostgreSQL, from a local `psql`: `psql "host=127.0.0.1 port=5433 dbname=hookferry_ingestion user=ingestion_svc"`, with the password `INGESTION_DB_PASSWORD` from `deploy/.env`. Or open a superuser shell in the container: `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec postgres psql -U postgres`. That needs no password, because the image trusts connections made inside the container; every connection from outside it needs its password.
- RabbitMQ management UI: <http://127.0.0.1:15672>, with `RABBITMQ_DEFAULT_USER` and `RABBITMQ_DEFAULT_PASS` from `deploy/.env`.
- Test destination: `curl -X POST http://127.0.0.1:8099/hook -d '{}'`, then `curl http://127.0.0.1:8099/__admin/requests`.

In PowerShell, run the same `docker compose` commands and use `curl.exe`. The `.env` step needs Git Bash.

## Continuous integration

GitHub Actions runs `./mvnw verify` on every pull request and every push to `main` (`.github/workflows/ci.yml`).

## Contributing

Engineering conventions are in [`CLAUDE.md`](CLAUDE.md) and [`.claude/skills/`](.claude/skills); tooling decisions are in [`docs/engineering/quality-tooling.md`](docs/engineering/quality-tooling.md). Accepted shortcuts and open review findings are tracked in [`docs/engineering/tech-debt.md`](docs/engineering/tech-debt.md).
