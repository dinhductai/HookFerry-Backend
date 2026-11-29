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

The services are walking-skeleton applications for now: each starts, reports its health and adds a correlation ID to every request. Management also stores endpoints in its own PostgreSQL database, seeds one development endpoint and serves the internal configuration API (S3). Ingestion and Delivery keep their own copies of that configuration, reconciled from Management at startup and every 60 seconds (S4). Ingestion accepts webhooks durably at `POST /hooks/{token}` (S5). The other features arrive task by task.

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

- Every service needs the [local infrastructure](#local-infrastructure) running and `deploy/.env` created; see [Management](#management) and [Ingestion and Delivery](#ingestion-and-delivery-configuration-replicas).
- The services listen on `127.0.0.1` only, because they have no authentication yet (it arrives in M1-4). Set `SERVER_ADDRESS` to change this, as the containers will in S13.
- Only the `health` Actuator endpoint is exposed.
- Logs are JSON lines in Elastic Common Schema. Every request gets an `X-Correlation-ID`: a caller's value is kept if it is 1 to 64 letters, digits, `-` or `_`, and a UUID is generated otherwise. The ID is returned in the response header and logged as `correlationId`, also while an error page is produced.

### Management

Management connects to `hookferry_management` on `127.0.0.1:5433` as `management_svc`, and Flyway creates its tables (`src/main/resources/db/migration/`) at the first start.

- **Configuration from `deploy/.env`.** Runs on this machine read the git-ignored `deploy/.env`, so its secrets live in one file. The import works whether the run starts in the repository root or in `management-service/`, which is where `spring-boot:run` and most IDEs start it. Environment variables override its values. A missing `MANAGEMENT_DB_PASSWORD` or `HOOKFERRY_INTERNAL_TOKEN`, or an invalid token or seed setting, stops the service at startup with a message that names the variable and never its value.
- **Development seed.** With `HOOKFERRY_DEV_SEED_ENABLED=true`, as `deploy/.env.example` sets it, every start creates or updates one project and one Generic endpoint with fixed IDs. The endpoint uses `HOOKFERRY_DEV_SEED_TOKEN` as its ingest token and `HOOKFERRY_DEV_SEED_DESTINATION` as its destination. A start with unchanged settings changes nothing, and a changed token or destination raises the endpoint's `config_version` by 1. The seed is off when the variable is unset.

```bash
./mvnw -pl management-service spring-boot:run
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec postgres \
  psql -U postgres -d hookferry_management -c 'select status, config_version from endpoint'
#  status | config_version
# --------+----------------
#  ACTIVE |              1
```

- **Internal configuration API.** `GET /internal/v1/ingestion/endpoints` and `/internal/v1/delivery/endpoints`, each also with `/{endpointId}`, give Ingestion and Delivery their own view of every endpoint. The ingestion view carries the ingest token only as its SHA-256 hash, and the delivery view carries the destination and nothing of the token. Every request needs `Authorization: Bearer <HOOKFERRY_INTERNAL_TOKEN>`; the contract, including the hash encoding and the errors, is in [`docs/api/internal-configuration-api.md`](docs/api/internal-configuration-api.md).
- **Security.** Spring Security, stateless and deny-by-default: only `GET /actuator/health` (and its `liveness` and `readiness` groups) is open, the internal API needs the token, and anything else gets 401, or 403 with the token. There is no login, session or cookie. A missing or malformed `HOOKFERRY_INTERNAL_TOKEN` stops the service at startup; it must be at least 43 characters, from at least 32 random bytes.
- **Errors** are RFC 9457 Problem Details with a `type` of `urn:hookferry:problem:<code>` and the request's `correlationId`, also for requests that never reach a controller.

```bash
internal_api() {
  sed -n 's/^HOOKFERRY_INTERNAL_TOKEN=/Authorization: Bearer /p' deploy/.env | curl -s -H @- "http://127.0.0.1:8091$1"
}
internal_api /internal/v1/ingestion/endpoints
# {"endpoints":[{"endpointId":"edc2df1c-…","configVersion":1,"status":"ACTIVE","sourceType":"GENERIC","ingestTokenSha256":"…"}]}
internal_api /internal/v1/delivery/endpoints/edc2df1c-cc35-4cef-a36d-48edc088de06
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8091/internal/v1/ingestion/endpoints   # 401 without the token
```

Never put the token in a command's arguments, as in `curl -H "Authorization: Bearer $TOKEN"`: other programs on the machine, and on most systems other users, can read a running program's arguments (`ps`, Task Manager, `/proc/<pid>/cmdline`). `internal_api` lets `sed` turn the line in `deploy/.env` into the header and hands it to curl on standard input (`-H @-`), so the token is in no argument and no shell variable. Define it once per Git Bash session, from the repository root. Windows PowerShell 5.1 changes what it pipes to `curl.exe`, so use Git Bash for these calls.

- **Tests never read `deploy/.env` and never touch the local databases.** Their classpath activates the `test` profile, which turns the import off, and every integration test class starts its own PostgreSQL in Testcontainers. The image is the local stack's `postgres:18.7-alpine`, pinned by digest. Testcontainers also starts its clean-up helper, `testcontainers/ryuk:0.14.0`. Docker must be running for `./mvnw verify`.

### Ingestion and Delivery: configuration replicas

Ingestion and Delivery each keep a copy of what they need from every endpoint's configuration in their own database, in the table `endpoint_replica`: Ingestion in `hookferry_ingestion` as `ingestion_svc`, Delivery in `hookferry_delivery` as `delivery_svc`. Flyway creates the table at the first start. Ingestion's copy holds the ingest token only as its SHA-256 hash; Delivery's holds the destination URL.

- **Configuration from `deploy/.env`**, as for Management. A missing `INGESTION_DB_PASSWORD` or `DELIVERY_DB_PASSWORD`, or a missing or malformed `HOOKFERRY_INTERNAL_TOKEN`, stops the service at startup with a message that names the variable and never its value.
- **Reconciliation.** The first run starts in the background as the service starts, so startup never waits for Management. The next starts `HOOKFERRY_CONFIG_RECONCILE_INTERVAL` after the previous one ended, and two runs never overlap. Each run:
  1. Fetches the whole list from Management's internal API, outside any database transaction, with a connect timeout of 2 s and a read timeout of 5 s (`hookferry.management.*` in `application.yaml`). Only a 200 answer is read, and only as strictly typed JSON; a redirect is never followed.
  2. Checks the whole answer: required fields, UUIDs, positive versions, known status and source type values, no repeated endpoint, and for Ingestion a 32-byte SHA-256 hash, held by no other endpoint. One invalid endpoint rejects the whole answer.
  3. Applies it in one transaction. An endpoint is written only if its `configVersion` is higher than the stored one, and `synced_at` records when that version was applied. Rows are never deleted: disabled and deleted endpoints stay, deleted ones as tombstones. Any failure rolls back the whole run.
- **When Management is down**, or answers with any status but 200 or with something invalid, the replica keeps its last state and the service keeps running. Each failed run logs one warning, `Configuration reconciliation failed`, with a `reason` (such as `UNAUTHORIZED`, `UNEXPECTED_STATUS`, `TIMEOUT`, `UNREACHABLE`, `INVALID_RESPONSE` or `DATABASE`) and a `replicaState`: `LAST_APPLIED`, with the number of endpoints and when the last version was applied, or `EMPTY` when no configuration has been applied yet. The warning never includes the token, a hash, a URL, Management's answer or an exception message. The next run tries again; nothing is retried within a run.
- **No request path calls Management.** Only the reconciler does, so a webhook (S5) or a delivery (S8) never waits on it. A change in Management reaches both copies within one interval, 60 s by default.

| Variable | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_MANAGEMENT_URL` | `http://localhost:8091` | Management's base URL; `http://management-service:8080` in Compose (S13) |
| `HOOKFERRY_CONFIG_RECONCILE_INTERVAL` | `60s` | Time from the end of one reconciliation to the start of the next |

Check that both copies match Management, with Management, Ingestion and Delivery running:

```bash
compose_psql() { docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec -T postgres psql -U postgres "$@"; }
compose_psql -d hookferry_management -c 'select id, status, config_version from endpoint'
compose_psql -d hookferry_ingestion -c 'select endpoint_id, status, config_version, synced_at from endpoint_replica'
compose_psql -d hookferry_delivery -c 'select endpoint_id, status, config_version, synced_at from endpoint_replica'
```

Tests replace Management with WireMock 3.13.2 (test scope only) and switch the schedule off (`hookferry.config-replica.scheduled=false`), so each test runs its reconciliations itself; one test switches it back on to check that the first run starts without delaying startup.

### Ingestion: durable webhook acceptance

`POST http://127.0.0.1:8092/hooks/{token}` accepts a webhook for the ACTIVE endpoint whose ingest token is `{token}`; the edge publishes it on port 8081 from S13. Ingestion finds the endpoint in its local replica only, so it keeps accepting webhooks while Management is down. Nothing is published yet: the outbox relay arrives in S6.

| Answer | When | Stored |
| --- | --- | --- |
| `200` with `{"eventId": "…"}` | The event and its `PENDING` `event.accepted` outbox record have committed together | One `intake_event`, one `outbox_message` |
| `404` `endpoint-not-found` | No ACTIVE endpoint has the token: unknown, rotated, disabled and deleted endpoints get the same answer | Nothing |
| `405` `method-not-allowed`, `Allow: POST` | Any other method, `HEAD`, `OPTIONS` (a CORS preflight too) and `TRACE` included, whatever the token. No CORS header is ever sent | Nothing |
| `413` `payload-too-large` | The body is over `HOOKFERRY_INGESTION_MAX_BODY_BYTES`, by its Content-Length or while streaming | Nothing |
| `503` `storage-unavailable` | PostgreSQL cannot be reached, or an insert or the commit fails | Nothing acknowledged; see below |
| `400` `bad-request` | The client stopped sending the body | Nothing |

Errors are Problem Details with the request's `correlationId`. Their `instance` never comes from the request path: it is `/hooks/***` when the request reached the webhook route, and `/` otherwise. Tomcat and Spring MVC route encoded and non-canonical spellings such as `/h%6Foks/{token}` or `/hooks;x=y/{token}` to the webhook handler too (TD-26). Requests Tomcat refuses before any servlet runs, such as an encoded slash in the path, get Tomcat's own fixed HTML 400 page, which shows no path.

- **What is stored:**
  - the body as raw bytes, whatever its content type, never parsed, with its size and SHA-256;
  - every header line, duplicates kept;
  - the raw query string;
  - the receive time;
  - the source address;
  - the correlation ID the response carries;
  - the request's `traceparent`, on the outbox record, only if it is one valid W3C version 00 value. A trace context that is invalid, all zeros or sent twice is dropped, and the webhook is still accepted.
- **The order of headers:** Tomcat hands headers over grouped by name, in the order each name first arrived, with each name's values in arrival order. Lines sent as `A`, `B`, `A` are stored as `A`, `A`, `B`, and every line carries the case of its name's first occurrence (TD-21).
- **The source address** is the TCP peer. `X-Forwarded-For` and `Forwarded` are stored as headers but never trusted (TD-22).
- **The body limit** applies while the body streams, also without a Content-Length. A Content-Length over the limit is refused before any byte is read. For a body far over the limit, Tomcat reads at most 2 MB more after answering, then closes the connection; a client still sending may see the connection reset instead of the 413 (TD-24). Each 413 is logged as `Webhook rejected: body too large` with the endpoint ID; a stored per-endpoint counter arrives with Ingestion's status API (TD-20).
- **A 503 or a lost answer does not prove that nothing was stored.** If the connection to PostgreSQL fails during the commit, or the client disconnects after the commit, the event may be stored although the provider saw no 200. A provider that sends it again then creates a second event. Delivery is at-least-once; deduplication of GitHub deliveries arrives in M2 (FR-17).
- **Logs** never contain the token, the query string, a header value or the body: an accepted webhook logs its event ID, endpoint ID and body size. An unexpected failure is logged with its class as `errorType` and the classes and stack frames of its cause chain, without any exception message, which could quote any of these; its `error.type` reads `RedactedFailure`. Two framework loggers that would quote a refused request's path, Spring MVC's `PageNotFound` and Tomcat's `Http11Processor`, are raised to `error` and `warn` in Ingestion, so their other diagnostic lines are not logged either.

| Variable or setting | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_INGESTION_MAX_BODY_BYTES` | `1048576` (1 MiB) | The largest body accepted. Each request being read holds its body in memory, so raise it with care (TD-25) |
| `spring.datasource.hikari.connection-timeout` | `2000` ms | How long a request waits for a free database connection, so a webhook gets 503 quickly while PostgreSQL is down. It bounds connection acquisition only, not the whole request (TD-23). After PostgreSQL returns, the pool reconnects with a backoff of up to the same 2 s, so the first requests may still get 503 |

Send a webhook to the development endpoint, in Git Bash from the repository root, with `compose_psql` from the replica section above. As with the internal API, the token goes to curl on standard input, in a curl config line, never in an argument:

```bash
webhook() {
  sed -n 's#^HOOKFERRY_DEV_SEED_TOKEN=\(.*\)#url = "http://127.0.0.1:8092/hooks/\1"#p' deploy/.env | curl -s -K - "$@"
}
printf '{"action":"opened"}' > sample.json
webhook -i -H 'Content-Type: application/json' --data-binary @sample.json   # 200 {"eventId":"…"}
compose_psql -d hookferry_ingestion -c "select event_id, body_size, encode(body_sha256, 'hex') from intake_event"
sha256sum sample.json                                                         # the same hash
```

## Local infrastructure

PostgreSQL, RabbitMQ and a test destination for deliveries (WireMock) run in Docker Compose. Every port listens on `127.0.0.1` only. Management uses PostgreSQL since S3, Ingestion and Delivery since S4.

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
    [A-Z]*=) printf '%s%s\n' "$line" "$(openssl rand -hex 32)" ;;
    *)       printf '%s\n' "$line" ;;
  esac
done < .env.example > .env
cd ..
```

- It copies `.env.example` and fills every empty value with a random secret: 32 bytes from OpenSSL's random generator, as 64 hexadecimal characters.
- It never overwrites an existing `deploy/.env`. PostgreSQL and RabbitMQ keep the credentials they were initialised with, so a new `.env` would lock the services out of the existing data.
- Never paste `deploy/.env` into an issue, a log or a chat.

When `.env.example` gains keys (S3 added the `HOOKFERRY_*` ones), add them to an existing `deploy/.env`. This appends only the keys that are missing, generates the empty ones, and leaves every existing line as it is; running it again changes nothing:

```bash
cd deploy
[ -z "$(tail -c 1 .env)" ] || echo >> .env
while IFS= read -r line; do
  case "$line" in
    [A-Z]*=*)
      grep -q "^${line%%=*}=" .env && continue
      case "$line" in
        *=) printf '%s%s\n' "$line" "$(openssl rand -hex 32)" ;;
        *)  printf '%s\n' "$line" ;;
      esac >> .env ;;
  esac
done < .env.example
cd ..
```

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
- PostgreSQL starts with `log_error_verbosity=terse`, `log_parameter_max_length_on_error=0`, `log_parameter_max_length=0` and `log_statement=none`. Its log then no longer quotes stored values in the detail of a constraint error, nor bind parameters, nor successful statements. A failed statement's text is still logged, so SQL typed by hand with literal values is quoted, and so is a value that fails to parse; never type a secret into `psql`. TD-14 in [`docs/engineering/tech-debt.md`](docs/engineering/tech-debt.md) lists what remains. A change to these settings applies when the container is recreated: `up -d --wait` recreates only `postgres` and keeps its volume.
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
