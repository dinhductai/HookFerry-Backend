# HookFerry Backend

An open-source, self-hostable webhook gateway for reliable event delivery, monitoring, debugging, automatic retries, replay, and failure simulation.

This repository holds the Java services. The dashboard lives in [HookFerry-Frontend](https://github.com/dinhductai/HookFerry-Frontend).

To run HookFerry, follow the [install guide](docs/install.md). This file is for working on it.

## Modules

| Module | Port | Purpose |
| --- | --- | --- |
| `management-service` | 8091 | Owns endpoint configuration and serves it to the other services |
| `ingestion-service` | 8092 | Accepts webhooks durably and publishes them through the outbox |
| `delivery-service` | 8093 | Delivers accepted events to their destinations, with retries and crash recovery |
| `bff-service` | 8094 | The dashboard's backend for frontend: relays its API calls to the services (M1-1); login arrives in M1-3 |
| `contracts` | — | Message records and names shared by the services; no Spring, no business logic |

The services are walking-skeleton applications for now: each starts, reports its health and adds a correlation ID to every request. Management also stores endpoints in its own PostgreSQL database, seeds one development endpoint and serves the internal configuration API (S3). Ingestion and Delivery keep their own copies of that configuration, reconciled from Management at startup and every 60 seconds (S4). Ingestion accepts webhooks durably at `POST /hooks/{token}` (S5) and publishes each one to RabbitMQ through its outbox (S6). Delivery stores each published event once, with its initial run (S7). The other features arrive task by task.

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
- The services listen on `127.0.0.1` only. `SERVER_ADDRESS` changes this; the containers set it, and publish no port (see [Run everything in containers](#run-everything-in-containers)).
- **Keycloak, for the internal API (M1-4).** Management checks Ingestion's and Delivery's service-account tokens, and they ask Keycloak for them, so a run on this machine needs Keycloak running and `deploy/keycloak/install.sh` run once ([Keycloak](#keycloak)). Keycloak's own network name, `keycloak`, does not resolve outside Compose: point the services at its published port instead, `HOOKFERRY_JWK_SET_URI=http://127.0.0.1:8180/auth/realms/hookferry/protocol/openid-connect/certs` for Management and Delivery (whose query API checks the operator's token) and `HOOKFERRY_TOKEN_URI=http://127.0.0.1:8180/auth/realms/hookferry/protocol/openid-connect/token` for Ingestion and Delivery. The tokens still name the public issuer, `http://hookferry.localhost:8080/auth/realms/hookferry`, which is Management's and Delivery's default. Without Keycloak, every service still starts; only the configuration sync fails, and the replicas keep their last state.
- Only the `health` Actuator endpoint is exposed.
- Logs are JSON lines in Elastic Common Schema. Every request gets an `X-Correlation-ID`: a caller's value is kept if it is 1 to 64 letters, digits, `-` or `_`, and a UUID is generated otherwise. The ID is returned in the response header and logged as `correlationId`, also while an error page is produced.

### Management

Management connects to `hookferry_management` on `127.0.0.1:5433` as `management_svc`, and Flyway creates its tables (`src/main/resources/db/migration/`) at the first start.

- **Configuration from `deploy/.env`.** Runs on this machine read the git-ignored `deploy/.env`, so its secrets live in one file. The import works whether the run starts in the repository root or in `management-service/`, which is where `spring-boot:run` and most IDEs start it. Environment variables override its values. A missing `MANAGEMENT_DB_PASSWORD`, an issuer or key-set address that is not an absolute `http` or `https` URL, or an invalid seed setting, stops the service at startup with a message that names the variable and never its value.
- **Development seed.** With `HOOKFERRY_DEV_SEED_ENABLED=true`, as `deploy/.env.example` sets it, every start creates or updates one project and one Generic endpoint with fixed IDs. The endpoint uses `HOOKFERRY_DEV_SEED_TOKEN` as its ingest token and `HOOKFERRY_DEV_SEED_DESTINATION` as its destination. A start with unchanged settings changes nothing, and a changed token or destination raises the endpoint's `config_version` by 1. The seed is off when the variable is unset.

```bash
./mvnw -pl management-service spring-boot:run
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec postgres \
  psql -U postgres -d hookferry_management -c 'select status, config_version from endpoint'
#  status | config_version
# --------+----------------
#  ACTIVE |              1
```

- **Internal configuration API.** `GET /internal/v1/ingestion/endpoints` and `/internal/v1/delivery/endpoints`, each also with `/{endpointId}`, give Ingestion and Delivery their own view of every endpoint. The ingestion view carries the ingest token only as its SHA-256 hash, and the delivery view carries the destination and nothing of the token. Every request needs a Keycloak access token of a service account (M1-4); the contract, including the hash encoding and the errors, is in [`docs/api/internal-configuration-api.md`](docs/api/internal-configuration-api.md).
- **Security.** Spring Security as an OAuth2 resource server, stateless and deny-by-default ([ADR 0010](docs/adr/0010-service-accounts-for-the-internal-api.md)). The internal API needs a token signed by the realm's key, from the issuer `HOOKFERRY_ISSUER_URI` (the public one), for the audience `hookferry-management`, unexpired (30 s of clock skew allowed), with the scope `config.read`, which only the `hookferry-ingestion` and `hookferry-delivery` service accounts get. No token, or an invalid one, gets 401 `unauthenticated` with `WWW-Authenticate: Bearer`; a valid token without the scope gets 403 `forbidden`. When the realm's keys cannot be fetched from `HOOKFERRY_JWK_SET_URI`, the answer is 503 `token-keys-unavailable`. Open without a token: `GET /actuator/health` (and its `liveness` and `readiness` groups), and `/.well-known/oauth-protected-resource`, the RFC 9728 metadata Spring Security 7 always serves. Anything else gets 401, or 403 with a token. There is no login, session or cookie.
- **Admin API** (M1-5). Projects and endpoints for the Operations app under `/api/management`, for the operator's token (audience `hookferry-management`, realm role `hookferry-admin`), reached through the BFF at the same paths. Every change sends the version it read in `If-Match`. A destination is saved only if its host resolves to no address the SSRF guard refuses (M1-6), with Delivery's settings; a host that does not resolve yet is saved, because Delivery checks again before every attempt. The destination is write-only once saved (M1-7): answers give its host and a display form such as `https://hooks.example.com/…`, never its path or query. Contract: [docs/api/management-api.md](docs/api/management-api.md); OpenAPI 3.1 at `/v3/api-docs` and `/v3/api-docs.yaml`.
- **Pending-ingestion status** (M1-9). `GET /api/ingestion/status` on Ingestion answers `{"pendingCount": 3, "oldestPendingSince": "2026-12-18T15:00:00Z"}`: the webhooks accepted and stored but not yet handed to RabbitMQ, for example while it is down (`null` when none waits). It needs the operator's token (audience `hookferry-ingestion`, realm role `hookferry-admin`) and is reached through the BFF at the same path; Operations shows a banner when a webhook has waited 30 s or more. The webhook path never needs a token.
- **Change notifications** (M1-5, [ADR 0011](docs/adr/0011-endpoint-changes-reach-the-replicas-through-an-outbox.md)). Every endpoint change writes a `change_outbox` row in its transaction; the `change-relay` thread publishes it as [`endpoint.changed`](docs/api/endpoint-changed-v1.md) to `hookferry.config`, with confirms and returns, and retries from 1 s to 60 s. Management needs the RabbitMQ login (`RABBITMQ_DEFAULT_USER`, `RABBITMQ_DEFAULT_PASS`, `RABBITMQ_DEFAULT_VHOST`) to start, but its health and APIs do not depend on the broker. Internal answers carry a `configurationEpoch` created with the database (TD-18).
- **Applying changes at once** (M1-5). Ingestion and Delivery consume `endpoint.changed` from `ingestion.config` and `delivery.config`: each message fetches that one endpoint from the internal API and applies it if it is newer, so a change usually reaches them within about a second; the 60 s reconciliation still heals anything lost. When Management's `configurationEpoch` changes, a replica replaces its whole copy and turns endpoints Management no longer has into tombstones ([consuming](docs/api/endpoint-changed-v1.md#consuming)).
- **Errors** are RFC 9457 Problem Details with a `type` of `urn:hookferry:problem:<code>` and the request's `correlationId`, also for requests that never reach a controller.

```bash
curl -s -o /dev/null -w '%{http_code}\n' http://127.0.0.1:8091/internal/v1/ingestion/endpoints   # 401 without a token
```

Calling the API by hand needs a service account's token from Keycloak; [`docs/api/internal-configuration-api.md`](docs/api/internal-configuration-api.md) shows how to ask for one without putting the secret or the token in a command's arguments, where other programs on the machine can read them (`ps`, Task Manager, `/proc/<pid>/cmdline`). The stack run checks the API with both accounts' tokens (R4).

- **Tests never read `deploy/.env` and never touch the local databases.** Their classpath activates the `test` profile, which turns the import off, and every integration test class starts its own PostgreSQL in Testcontainers. The image is the local stack's `postgres:18.7-alpine`, pinned by digest. Testcontainers also starts its clean-up helper, `testcontainers/ryuk:0.14.0`. Docker must be running for `./mvnw verify`.

### Ingestion and Delivery: configuration replicas

Ingestion and Delivery each keep a copy of what they need from every endpoint's configuration in their own database, in the table `endpoint_replica`: Ingestion in `hookferry_ingestion` as `ingestion_svc`, Delivery in `hookferry_delivery` as `delivery_svc`. Flyway creates the table at the first start. Ingestion's copy holds the ingest token only as its SHA-256 hash; Delivery's holds the destination URL.

- **Configuration from `deploy/.env`**, as for Management. A missing `INGESTION_DB_PASSWORD` or `DELIVERY_DB_PASSWORD`, or a missing or malformed `HOOKFERRY_INGESTION_CLIENT_SECRET` or `HOOKFERRY_DELIVERY_CLIENT_SECRET` (at least 32 letters, digits, `-` or `_`), stops the service at startup with a message that names the variable and never its value.
- **Service accounts (M1-4).** Each service asks Keycloak for its own account's token, `hookferry-ingestion` or `hookferry-delivery`, by the client-credentials grant, with its secret in HTTP Basic, and sends it to Management as a bearer token. The token is kept in memory and reused until 60 s before it expires (Keycloak issues them for 5 minutes); a 401 or 403 from Management drops it, so the next run asks for a new one. Keycloak is asked only from the reconciler, never on a request path, with the same 2 s and 5 s timeouts and no redirect.
- **Reconciliation.** The first run starts in the background as the service starts, so startup never waits for Management. The next starts `HOOKFERRY_CONFIG_RECONCILE_INTERVAL` after the previous one ended, and two runs never overlap. Each run:
  1. Gets a token if it holds no valid one, then fetches the whole list from Management's internal API, outside any database transaction, with a connect timeout of 2 s and a read timeout of 5 s (`hookferry.management.*` in `application.yaml`). Only a 200 answer is read, and only as strictly typed JSON; a redirect is never followed.
  2. Checks the whole answer: required fields, UUIDs, positive versions, known status and source type values, no repeated endpoint, and for Ingestion a 32-byte SHA-256 hash, held by no other endpoint. One invalid endpoint rejects the whole answer.
  3. Applies it in one transaction. An endpoint is written only if its `configVersion` is higher than the stored one, and `synced_at` records when that version was applied. Rows are never deleted: disabled and deleted endpoints stay, deleted ones as tombstones. Any failure rolls back the whole run.
- **When Management is down**, or answers with any status but 200 or with something invalid, the replica keeps its last state and the service keeps running. Each failed run logs one warning, `Configuration reconciliation failed`, with a `reason` (such as `TOKEN_UNAVAILABLE` when Keycloak gives no token, logged with its status and OAuth error code only, `UNAUTHORIZED`, `UNEXPECTED_STATUS`, `TIMEOUT`, `UNREACHABLE`, `INVALID_RESPONSE` or `DATABASE`) and a `replicaState`: `LAST_APPLIED`, with the number of endpoints and when the last version was applied, or `EMPTY` when no configuration has been applied yet. The warning never includes a secret, a token, a hash, a URL, Management's answer or an exception message. The next run tries again; nothing is retried within a run.
- **No request path calls Management.** Only the reconciler does, so a webhook (S5) or a delivery (S8) never waits on it. A change in Management reaches both copies within one interval, 60 s by default.

| Variable | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_MANAGEMENT_URL` | `http://localhost:8091` | Management's base URL; `http://management-service:8080` in Compose (S13) |
| `HOOKFERRY_CONFIG_RECONCILE_INTERVAL` | `60s` | Time from the end of one reconciliation to the start of the next |
| `HOOKFERRY_TOKEN_URI` | `http://keycloak:8080/auth/realms/hookferry/protocol/openid-connect/token` | Keycloak's token endpoint; `http://127.0.0.1:8180/…` for a run on this machine |
| `HOOKFERRY_INGESTION_CLIENT_SECRET`, `HOOKFERRY_DELIVERY_CLIENT_SECRET` | none | The service account's secret; `install.sh` sets the same value in Keycloak |

Check that both copies match Management, with Management, Ingestion and Delivery running:

```bash
compose_psql() { docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec -T postgres psql -U postgres "$@"; }
compose_psql -d hookferry_management -c 'select id, status, config_version from endpoint'
compose_psql -d hookferry_ingestion -c 'select endpoint_id, status, config_version, synced_at from endpoint_replica'
compose_psql -d hookferry_delivery -c 'select endpoint_id, status, config_version, synced_at from endpoint_replica'
```

Tests replace Management with WireMock 3.13.2 (test scope only) and switch the schedule off (`hookferry.config-replica.scheduled=false`), so each test runs its reconciliations itself; one test switches it back on to check that the first run starts without delaying startup.

### Ingestion: durable webhook acceptance

`POST http://127.0.0.1:8092/hooks/{token}` accepts a webhook for the ACTIVE endpoint whose ingest token is `{token}`; the edge publishes it on port 8081 from S13. Ingestion finds the endpoint in its local replica only, so it keeps accepting webhooks while Management or RabbitMQ is down. The [outbox relay](#ingestion-outbox-relay) publishes each accepted event.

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
- **The source address** depends on how Ingestion is reached:
  - Run from the IDE, or reached directly, it is the TCP peer. `X-Forwarded-For` and `Forwarded` are stored as headers but never trusted: by default Ingestion trusts no proxy (`server.tomcat.remoteip.internal-proxies` is empty).
  - Through a configured trusted proxy, it is the address in that proxy's `X-Forwarded-For`, and Tomcat removes that header. In containers, Compose trusts the edge's fixed address only, and the edge replaces `X-Forwarded-For` with the address it saw (TD-22, resolved in S13; see "What the edge does"). `Forwarded` and `X-Real-IP` are never used.
- **The body limit** applies while the body streams, also without a Content-Length. A Content-Length over the limit is refused before any byte is read. For a body far over the limit, Tomcat reads at most 2 MB more after answering, then closes the connection; a client still sending may see the connection reset instead of the 413 (TD-24). Each 413 is logged as `Webhook rejected: body too large` with the endpoint ID; a stored per-endpoint counter arrives with Ingestion's status API (TD-20).
- **A 503 or a lost answer does not prove that nothing was stored.** If the connection to PostgreSQL fails during the commit, or the client disconnects after the commit, the event may be stored although the provider saw no 200. A provider that sends it again then creates a second event. Delivery is at-least-once; deduplication of GitHub deliveries arrives in M2 (FR-17).
- **Logs** never contain the token, the query string, a header value or the body: an accepted webhook logs its event ID, endpoint ID and body size. An unexpected failure is logged with its class as `errorType` and the classes and stack frames of its cause chain, without any exception message, which could quote any of these; its `error.type` reads `RedactedFailure`. Two framework loggers that would quote a refused request's path, Spring MVC's `PageNotFound` and Tomcat's `Http11Processor`, are raised to `error` and `warn` in Ingestion, so their other diagnostic lines are not logged either.

| Variable or setting | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_INGESTION_MAX_BODY_BYTES` | `1048576` (1 MiB) | The largest body accepted, at most `8388608` (8 MiB); a larger value stops the service at startup. Every accepted webhook must fit in one RabbitMQ message, which is limited to 16 MiB by default, after base64 (see the outbox relay). Each request being read holds its body in memory, so raise it with care (TD-25) |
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

### Ingestion: outbox relay

The relay publishes every `PENDING` outbox record as an [`event.accepted` v1 message](docs/api/event-accepted-v1.md) and marks it `DISPATCHED` only after RabbitMQ has confirmed the message and has not returned it. It runs on a thread of its own, `outbox-relay`: one run as the service starts, then `HOOKFERRY_OUTBOX_POLL_INTERVAL` after the end of each run, so runs never overlap. Configuration reconciliation runs on Spring's scheduler thread, so neither delays the other.

- **A run** takes up to 50 due records, the earliest due first, and handles them one after the other. For each, it:
  1. puts the record's stored correlation ID into the logging context;
  2. counts the attempt and sets the next one's time, before anything is published;
  3. loads the event, builds the message and publishes it to the durable topic exchange `hookferry.events` with the routing key `event.accepted`: persistent, with the mandatory flag and a correlated publisher confirm;
  4. waits up to 5 s for the confirm, then marks the record `DISPATCHED` and clears `last_error`, or stores the reason and leaves it `PENDING`.

  No database transaction, connection or row lock is held while it waits, and only one event's body is in memory at a time.
- **Ingestion declares only `hookferry.events`**, each time a connection to RabbitMQ opens. Delivery declares its queue `delivery.events` (S7). Until Delivery has run once, every message comes back as a return, and records stay `PENDING`.
- **Retries.** The next attempt comes 1 s after the first fails, then 2 s, 4 s and so on, doubling up to 60 s, and repeats every 60 s for as long as it takes; nothing gives up on a record. The delay counts from the end of the failed attempt, so a publish that waited 5 s for its confirm still waits its full backoff. If an attempt never reports back (the service stops, or the database fails), the delay counts from its start, set before anything was published.
- **At least once.** If the service stops, or the `DISPATCHED` update fails, after RabbitMQ has confirmed a message, the record stays `PENDING` and the same message, with the same `message_id`, is published again after its backoff. A confirm timeout can do the same, because RabbitMQ may still have the message. Delivery ignores a message ID it has already processed (S7).

| `last_error` | Meaning | The run |
| --- | --- | --- |
| `RETURNED` | Confirmed, but returned first: no queue is bound for `event.accepted`, for example before Delivery has declared `delivery.events` | Goes on |
| `NACKED` | RabbitMQ refused the message, or its channel closed before the confirm, for example because `hookferry.events` is missing (TD-29) | Goes on |
| `TIMEOUT` | No confirm within 5 s | Stops |
| `CONNECTION_FAILED` | No connection could be opened: RabbitMQ is down or unreachable, the TCP connect or AMQP handshake timed out, or the login or virtual host was refused | Stops |
| `PUBLISH_FAILED` | The connection was open but sending failed: a channel could not be opened in time, or an I/O error | Stops |
| `UNEXPECTED` | Any other error while building or sending the message: a bug, logged with its stack frames and no message | Goes on |

A run that stops leaves the remaining records due for the next run without counting an attempt, so a broker that is down is waited on once per run, not once per record.

- **Message size.** RabbitMQ refuses a message over its `max_message_size`, 16 MiB by default in the pinned 4.4.1 image, by closing the channel; the record then fails with `NACKED`. Base64 makes the largest accepted body, 8 MiB, 11,184,812 bytes; the request line and headers, at most 8 KB (`server.max-http-request-header-size`), at most double in JSON; the rest of the envelope is under 1 KiB. Every webhook Ingestion accepts therefore fits, with about 5 MiB to spare, as a test against the real broker shows.
- **A record too large for the broker** can exist only if it was accepted before this limit, under a larger body limit. It stays `PENDING` with `last_error = NACKED` and is tried again every 60 s. Each attempt logs the relay's warning and Spring's error for the closed channel, which quotes the message size and the broker's limit. It is never discarded and never marked `DISPATCHED`, and the records behind it are still published. Find such records with `select o.message_id, e.body_size from outbox_message o join intake_event e using (event_id) where o.status = 'PENDING' and e.body_size > 8388608`. Releasing them needs an operator decision; the tools for it arrive with M2's recovery work (TD-32).
- **While RabbitMQ is down**, webhooks still get 200, and the health endpoint stays `UP`: Ingestion's health has no RabbitMQ check, because the broker does not stop it from accepting (TD-31). Each run tries one record, and that attempt logs Spring's `Attempting to connect` and one warning (TD-28). Once RabbitMQ is back, every waiting record is published at its next attempt, at most 60 s later.
- **Required settings:** `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` and `RABBITMQ_DEFAULT_VHOST`. Compose gives it its own broker user, `ingestion_svc` with `INGESTION_RABBITMQ_PASSWORD` from `deploy/.env`, allowed only its own exchanges and queues (TD-50). Without one of them the service does not start, with a message that names the variable and never its value. A broker that is configured but down does not stop it: nothing connects at startup.
- **Logs:** `Outbox record dispatched` (info) and `Outbox publish failed; the record stays pending` (warning) carry `messageId`, `eventId`, `attempt` and, for a failure, `reason` and `nextAttemptAt`, with the record's `correlationId`. They never carry the body, a header, the query string or an exception message. Spring logs the AMQP user and virtual host when it connects, never the password.

| Limit | Value | Bounds |
| --- | --- | --- |
| `spring.rabbitmq.connection-timeout` | 5 s | The TCP connect; the client's default is 60 s |
| AMQP handshake | 10 s | Logging in once connected; the client's default |
| `spring.rabbitmq.channel-rpc-timeout` | 5 s | Each channel request, such as opening a channel or switching it to confirms; Spring's default is 10 min |
| `hookferry.outbox.confirm-timeout` | 5 s | The wait for one publish's confirm |
| Writing the message | None | A broker that blocks publishers, for example on a memory or disk alarm, holds the write until the alarm ends (TD-27) |

| Variable or setting | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_OUTBOX_POLL_INTERVAL` | `500ms` | Time from the end of one relay run to the start of the next |
| `hookferry.outbox.batch-size` | `50` | The most records one run publishes |
| `hookferry.outbox.confirm-timeout` | `5s` | How long one publish waits for its confirm |

Watch the outbox, in Git Bash from the repository root, with `compose_psql` and `webhook` from the sections above. `rabbitmqadmin` runs inside the RabbitMQ container and takes the login from that container's own environment, so no password appears in a command:

```bash
compose_rabbitmqadmin() {
  docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec -T rabbitmq sh -c \
    'RABBITMQADMIN_USERNAME="$RABBITMQ_DEFAULT_USER" RABBITMQADMIN_PASSWORD="$RABBITMQ_DEFAULT_PASS" RABBITMQADMIN_TARGET_VHOST="$RABBITMQ_DEFAULT_VHOST" rabbitmqadmin --non-interactive "$@"' \
    rabbitmqadmin "$@"
}
webhook -H 'Content-Type: application/json' --data-binary @sample.json
compose_psql -d hookferry_ingestion -c 'select message_id, status, last_error, publish_attempts, next_attempt_at from outbox_message'
# Before Delivery has ever run: PENDING and RETURNED, publish_attempts growing. Start Delivery (next section):
# DISPATCHED at the record's next attempt.
compose_rabbitmqadmin list queues
```

Never declare `delivery.events` by hand: Delivery declares it with its dead-letter settings, and RabbitMQ refuses to declare an existing queue again with other arguments (see the recovery in the next section).

Tests use a RabbitMQ from the same pinned image (Testcontainers) and switch the relay's schedule off (`hookferry.outbox.scheduled=false`), so each test runs the relay itself; the schedule tests switch it back on. A paused container stands in for a broker that stops answering.

### Delivery: idempotent consumer

Delivery consumes the `event.accepted` messages from the queue `delivery.events` and turns each one into exactly one stored event and one `INITIAL` run, `QUEUED` and due at once, with no attempt yet; the dispatcher (below) sends it. It acknowledges a message only after the transaction that stores it has committed, and never calls Management or Ingestion.

- **One transaction per message:** the message ID in `processed_message` with the event it carried (`INSERT ... ON CONFLICT DO NOTHING`), the event with its exact body, headers and source address, and the run. If any statement or the commit fails, nothing of it stays. The run keeps a snapshot of the destination Delivery's replica holds for the endpoint, or `null` while the replica does not have the endpoint yet.
- **Three unique keys** protect against repeats: the message ID, the event ID, and one `INITIAL` run per event (`one_initial_run_per_event`).
- **Identity:** a known message ID is a redelivery only if it carries the event recorded with it (Flyway V3), with the same immutable data. A message ID recorded before V3 has no event recorded: for those, only the event in the message is checked against what is stored, so such a message ID carrying another stored event, with that event's exact data, would still pass as a duplicate. The association is never filled in from a message (TD-34).
- **Topology**, declared by Delivery whenever a connection opens:
  - `hookferry.events`, exactly as Ingestion declares it, so either service may start first;
  - `delivery.events`, a classic durable queue bound with `event.*`;
  - `hookferry.dlx` (direct) and `delivery.events.dlq`, where refused messages go.

  Why classic queues, and what RabbitMQ 4.4 says about delivery limits and dead-lettering: [ADR 0003](docs/adr/0003-classic-durable-queues-with-a-dead-letter-queue.md).
- **One consumer**, prefetch 10 (`hookferry.consumer.prefetch`), manual acknowledgement, each message settled on its own (`multiple=false`):

| The message | Delivery | RabbitMQ |
| --- | --- | --- |
| New and valid | Stores the event and its run | `basic.ack` after the commit |
| A message ID already processed, carrying the same event | Changes nothing | `basic.ack` |
| Invalid: properties, JSON, a field, the body against its size or SHA-256, or the envelope against the properties | Stores nothing | `basic.nack` without requeue: dead-lettered to `delivery.events.dlq` |
| Conflicting: a known message ID recorded for another event, the stored event under another message ID, or changed event data | Stores nothing, changes nothing | Dead-lettered |
| Storage fails: PostgreSQL down, a statement or the commit fails, whatever the SQL state | Rolls back | After a pause, `basic.nack` with requeue |

- **What is checked** before anything is stored: `message_id` a UUID, `type` `event.accepted`, `content_type` `application/json`, a valid `x-correlation-id`; one JSON object, valid UTF-8, no repeated key, nothing after it; every required field present with its JSON type; UUIDs; ISO-8601 timestamps with an offset, years 1 to 9999 and at most microseconds; the source address an IP literal, never looked up; `method` `POST`; header pairs of two strings; canonical base64; the body's size and SHA-256; no NUL character or unpaired surrogate in stored text; the envelope's message ID, type and correlation ID equal to the properties. Unknown fields are ignored, and there is no size limit below what RabbitMQ carries, so the 8 MiB bodies Ingestion accepts and larger earlier ones are read.
- **Retries:** when storing fails, the consumer pauses 1 s, then 2 s, 4 s and so on up to 30 s, and returns the message to the queue, for as long as it takes; a valid message is never dead-lettered because storage was down. The pause runs after the transaction has ended, with no database connection held. The failure count belongs to the consumer, not to a message, so no list of message IDs grows: it counts failures in a row across messages, and any message stored or recognised as a duplicate resets it, as does a restart. While the pause runs, the message stays unacknowledged. Stopping the consumer waits up to 5 s, then interrupts the pause and closes the channel: RabbitMQ returns the message to the queue, neither acknowledged nor dead-lettered, and it is stored after the restart.
- **A failed acknowledgement or refusal** leaves its outcome unknown, and the channel may still be open, holding the message. Delivery then aborts the underlying channel instead of settling again: RabbitMQ returns every unacknowledged message on it to the queue, and a new consumer processes them, a stored one as a duplicate. Nothing is dead-lettered or settled twice for that. The RabbitMQ client marks an aborted channel closed before it sends anything, so it cannot stay open; if it ever did, Delivery resets its connection to RabbitMQ, which closes every channel.
- **Memory:** up to 10 unacknowledged messages wait in the consumer, each at most about 11 MB for an 8 MiB body, or up to RabbitMQ's 16 MiB limit for a message accepted before that body limit: about 160 MB at most, plus the one being stored.
- **While RabbitMQ is down**, Delivery starts and runs, its health stays `UP` (no RabbitMQ check, as in Ingestion), and the consumer reconnects every 5 s. Messages are durable and persistent, so they survive a broker restart.
- **Required settings:** `RABBITMQ_USERNAME`, `RABBITMQ_PASSWORD` and `RABBITMQ_DEFAULT_VHOST`, as in Ingestion: Compose gives it `delivery_svc` with `DELIVERY_RABBITMQ_PASSWORD`. The database connection wait is 2 s, so the consumer notices a PostgreSQL outage quickly.
- **Logs:** `Event stored`, `Message already processed; nothing changed`, `Message refused; it goes to the dead-letter queue` (with `problem` and `field`) and `Message not stored; it goes back to the queue after a pause` (with `reason`, `errorType`, `consecutiveFailures` and `retryInMillis`) carry the `messageId` and the message's `correlationId`, only if that is valid. They never carry the body, a header, the query string, the destination or an exception message.

| Setting | Default | Meaning |
| --- | --- | --- |
| `hookferry.consumer.prefetch` | `10` | Unacknowledged messages RabbitMQ sends ahead to the consumer, 1 to 250 |
| `spring.datasource.hikari.connection-timeout` | `2000` ms | How long a message waits for a database connection before it goes back to the queue |

See what Delivery stored and refused, with Ingestion and Delivery running and `compose_rabbitmqadmin` from the section above:

```bash
webhook -H 'Content-Type: application/json' --data-binary @sample.json
compose_psql -d hookferry_delivery -c 'select e.event_id, e.body_size, r.kind, r.status, r.attempt_count from event e join delivery_run r using (event_id)'
compose_rabbitmqadmin list queues                          # delivery.events drains; refused messages wait in delivery.events.dlq
compose_rabbitmqadmin get messages --queue delivery.events.dlq --count 1 --ack-mode ack_requeue_true
```

**Schema versions.** Flyway applies Delivery's migrations at startup, so a new version migrates the database before it consumes:

- **V3** adds `processed_message.event_id` and the check `processed_message_event_id_required`, `NOT VALID`: rows written before V3 keep a null event ID and are not checked, but every new row must carry one. It rewrites no table data.
- **Forward only.** A Delivery older than V3 inserts message IDs without an event ID, which the check refuses, so it must not run against a V3 database: the version at `7bb7c77` would dead-letter every message, later ones would retry them for ever. Fix forward rather than roll back. Dropping the check or the column is a manual operator decision, never automatic.
- Delivery never updates `processed_message` rows. A row written before V3 cannot be updated without giving it an event ID, because the check applies to updates too.

**If `delivery.events` exists with other arguments**, for example declared by hand without its dead-letter settings, Delivery refuses to start with `PRECONDITION_FAILED`; it never deletes, empties or declares that queue again. To recover:

1. Stop Delivery. Note how many messages the queue holds (`compose_rabbitmqadmin list queues`), and their `message_id`s (`compose_rabbitmqadmin get messages --queue delivery.events --count <n> --ack-mode ack_requeue_true`).
2. Delete it: `compose_rabbitmqadmin delete queue --name delivery.events`.
3. Start Delivery; it declares the queue with the right arguments.
4. If the deleted queue held messages, have Ingestion publish them again, with the same message IDs: `compose_psql -d hookferry_ingestion -c "update outbox_message set status = 'PENDING', next_attempt_at = now(), dispatched_at = null where message_id in ('<id>', ...)"`. Delivery ignores any it already has.

Tests use a RabbitMQ and a PostgreSQL from the same pinned images (Testcontainers), and switch the consumer off (`hookferry.consumer.auto-startup=false`) except where they consume. The failures they show are real: triggers, a database that refuses connections, a broker stopped inside its container, a connection closed between commit and acknowledgement, and a queue declared by hand; only the pause before a retry is recorded instead of slept.

### Delivery: dispatcher and crash recovery

Delivery sends each queued run to its destination, records every attempt in `delivery_attempt`, and takes back runs that a crash or a lost result left `IN_PROGRESS`. Since M2-1 it sends a run again when that can help ([ADR 0015](docs/adr/0015-failed-attempts-are-retried-by-the-same-run.md)). Delivery never calls Management for it: a run uses its destination snapshot.

- **Three steps, and no transaction during HTTP:**
  1. **Claim**, one short transaction, one worker at a time: the earliest due `QUEUED` run whose endpoint is sending fewer than its limit (M2-2, [ADR 0016](docs/adr/0016-one-claim-at-a-time-keeps-each-endpoints-limit.md)) becomes `IN_PROGRESS` with a 60 s lease; its attempt count goes up and its attempt row is inserted. It commits before anything is sent, and loads the body of that one event only.
  2. **Send**, with no transaction, connection or lock held.
  3. **Record**, one short transaction: the attempt's outcome and the run's status together, only if the run is still `IN_PROGRESS` with the same attempt number. A worker whose run was recovered in the meantime, or has a newer attempt, changes nothing.

  Why leases fenced by the attempt number, and the alternatives: [ADR 0004](docs/adr/0004-dispatch-runs-with-leases-fenced-by-attempt-number.md).
- **Workers:** 16 threads (4 before M2-2), `delivery-worker-1` to `-16`, each sending one run at a time. An idle worker looks again after 250 ms. After a failed claim, or a result it could not store, a worker pauses 1 s, doubling up to 30 s; it never sends that attempt again.

| What happened | Attempt `outcome` and `error_detail` | Run |
| --- | --- | --- |
| A 2xx status | `SUCCEEDED` | `SUCCEEDED` |
| 408, 429 or any 5xx | `HTTP_ERROR`, with the status and the first 16 KiB of the body | Retried |
| Any other status, a redirect included (never followed) | `HTTP_ERROR`, the same | `FAILED` |
| No connection within 5 s, or no status within the endpoint's timeout | `TIMEOUT`: `CONNECT_TIMEOUT`, `RESPONSE_TIMEOUT` | Retried |
| The host has no address, the connection could not be opened, the TLS handshake failed, or the connection failed before a status | `CONNECTION_ERROR`: `DNS_FAILED`, `CONNECT_FAILED`, `TLS_FAILED`, `CONNECTION_LOST` | Retried |
| The certificate is untrusted, expired or for another host | `CONNECTION_ERROR`: `TLS_CERTIFICATE_INVALID` | `FAILED` |
| Refused before any connection: the destination is not allowed, or a header cannot be sent unchanged | `BLOCKED`: `DESTINATION_BLOCKED`, `HOST_NOT_ALLOWED`, `USER_INFO_NOT_ALLOWED`, `UNSUPPORTED_SCHEME`, `INVALID_DESTINATION`, `UNSENDABLE_HEADER`, `UNSENDABLE_REQUEST` | `FAILED` |
| The lease expired before the attempt was recorded | `INTERRUPTED`: `LEASE_EXPIRED`, written by lease recovery | `QUEUED` again |

- **Requests at once (M2-2):** each endpoint sets how many of its webhooks are being sent at the same moment at most, 1 to 16, 5 by default. An endpoint at its limit does not hold up the others. After a crash, interrupted runs keep their places until their leases end. After a timeout the place is free, although the destination may still be working on that request.
- **Retries (M2-1, M2-2):** each endpoint sets how many attempts a run gets, 1 to 20, 7 by default: at once, then after 10 s, 1 min, 5 min, 30 min, 2 h, 6 h and every 4 h after that, each wait varied by up to 10%. When the last one fails too, or the next one would start more than 72 h after the first, the run ends `EXHAUSTED`. A `Retry-After` on a 429 or 503, in seconds or as a date, lengthens the wait, up to the schedule's longest. A run that waits is `QUEUED` with its next attempt's time, so it survives a restart, and a change to its endpoint cancels it like any queued run.
- **Outcome rules:** `error_detail` holds only these fixed codes, never an exception message. Once a status has arrived, it decides the outcome even if reading the body then fails or reaches the deadline: the excerpt keeps what was read, and `error_detail` says `RESPONSE_BODY_FAILED` or `RESPONSE_BODY_TIMEOUT`. Anything unforeseen while sending, such as a bug, is recorded as `CONNECTION_ERROR` with `UNEXPECTED_FAILURE` and retried on the same schedule.
- **What each attempt sends:** a `POST` with the original body bytes to the destination snapshot exactly as configured, its own path and query included; the incoming query string is never added. The stored headers follow in their order, duplicates kept, without these, ignoring case:
  - the hop-by-hop headers `Connection`, `Keep-Alive`, `Proxy-Authenticate`, `Proxy-Authorization`, `Proxy-Connection`, `TE`, `Trailer`, `Transfer-Encoding`, `Upgrade` and `HTTP2-Settings`, and every header a `Connection` header names;
  - `Host`, `Content-Length` and `Expect`, which the client sets or refuses itself;
  - `X-Correlation-ID`, `traceparent`, `tracestate` and `baggage`: internal correlation and tracing context never reaches a destination;
  - `Cookie`, every line of it: a cookie belongs to a session with the host that set it, never to the destination, and may be a session credential;
  - every incoming `X-HookFerry-*` header.

  Nothing removed is added back. Then come exactly one each of `X-HookFerry-Event-Id`, `X-HookFerry-Run-Id`, `X-HookFerry-Attempt` (the attempt number) and `X-HookFerry-Run-Kind`.
- **The HTTP client** is Apache HttpClient 5 (since M1-6), one for the service: HTTP/1.1, no proxy, redirects never followed, no automatic retry, no cookies or authentication, no content decompression, and the JVM's TLS certificate and host name checks.
  - The endpoint's timeout (M2-2), 1 to 30 s and 10 s by default, covers the whole exchange, resolving the host, connecting and the 16 KiB excerpt included. The exchange runs on its own virtual thread, so even a slow DNS lookup never holds the worker past the deadline. The client stops reading once the excerpt is full and discards that connection, so a large or endless body neither fills memory nor holds the worker. A response may have at most 64 header lines of at most 8 KiB.
  - A timed-out or interrupted exchange is cancelled and its connection closed, but cancelling cannot undo what the destination already received: it may have processed a request recorded as `TIMEOUT` or `INTERRUPTED`.
  - The client never repeats a request. After a failed connect or TLS handshake it tries the next resolved address, when nothing was sent yet, and reports the last address's failure.
  - What the client adds: the stored headers go first, in their order, then `Host`, `Content-Length`, `Connection: keep-alive` and `User-Agent: Apache-HttpClient/<version> (Java/<version>)`. Header lines are ASCII, so a header whose value holds any other character, or whose name is no token, is `BLOCKED` with `UNSENDABLE_HEADER` instead of being sent changed (TD-39).
- **SSRF guard (M1-6, ADR 0012):** every address a destination's host resolves to is checked before Delivery connects, and the connection goes only to an address from that checked answer, so a DNS change between check and connect cannot move it. If any one address is not allowed, the whole host is refused: the attempt is `BLOCKED` with `DESTINATION_BLOCKED` and nothing is sent. A host without an address is `CONNECTION_ERROR` with `DNS_FAILED`. IP literals, `[::1]` and shorthand forms such as `127.1` go through the same check.
  - Always blocked: unspecified (`0.0.0.0/8`, `::`), the cloud metadata addresses `169.254.169.254` and `fd00:ec2::254`, multicast, broadcast and `240.0.0.0/4`, documentation and benchmarking ranges, `100::/64`, Teredo (`2001::/32`) and IPv4-compatible IPv6.
  - Private, blocked unless `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=true`: loopback, `10/8`, `172.16/12`, `192.168/16`, `100.64/10`, `fc00::/7`, and link-local `169.254/16` and `fe80::/10`. The development file sets it, because its test destination is a container; a destination on the host machine needs it too.
  - IPv4-mapped, NAT64 and 6to4 IPv6 addresses are judged by the IPv4 address inside them.
  - A refusal logs the kind of address and the setting, never the host or the address. A pooled connection is reused for at most 60 s, so it never outlives its check by much.
  - Management checks the same table when a destination is saved or changed, with the same two settings, and answers 400 `invalid-request` naming the setting, never the address. The DNS lookup runs before the transaction. The development seed is not checked there; Delivery's check still applies to it.
  - Runs on this machine read `deploy/.env`: a seed destination on `localhost` now needs `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=true` there.
- **Allow-list (`HOOKFERRY_DELIVERY_ALLOWED_HOSTS`, empty by default since M1-6):** if set, a destination's host must equal an entry, ignoring case, and still pass the SSRF guard. No wildcard, suffix or substring: `localhost.example.com`, `localhost.` and `127.0.0.1` are not `localhost`. Empty allows any host the guard allows. It is the skeleton's mode, kept as a rollback and an extra restriction. Every destination must be an absolute `http` or `https` URI with a server host and no user information. Delivery refuses to start with an entry that is not a plain host.
- **A run without a destination**, created before the replica had its endpoint (S7), takes the destination from the replica when it is claimed and keeps it as its snapshot. While the replica still lacks the endpoint, the run waits 60 s and is looked at again, with no attempt counted. A day after its creation it is `CANCELLED` with `ENDPOINT_UNKNOWN` (TD-38).
- **Endpoint changes** (M1-5). When Delivery stores a change to an endpoint, the same transaction cancels its `QUEUED` runs: all of them if the endpoint is now disabled or deleted (`ENDPOINT_DISABLED`, `ENDPOINT_DELETED`), and those whose destination snapshot is not the new destination (`DESTINATION_CHANGED`). A run `IN_PROGRESS` keeps its lease and finishes its attempt against its own destination: it is never cancelled mid-request. The claim checks the replica again, so a run created from an older replica row is cancelled rather than sent, and an event for a disabled or deleted endpoint is stored with a run already `CANCELLED`.
- **Lease recovery** runs on its own thread, `delivery-recovery`, at startup and every 15 s, whatever the workers are doing.
  - In one transaction per 100 runs, each `IN_PROGRESS` run whose lease has expired gets its unfinished attempt marked `INTERRUPTED` and is queued again, due at once. The next claim sends attempt 2, with `X-HookFerry-Attempt: 2`.
  - Runs being recorded or recovered elsewhere at that moment are skipped, so each is recovered once.
  - Under normal database and scheduler operation, a run is back in the queue at most about 75 s after its claim: the 60 s lease, then up to one 15 s recovery interval, which starts when the previous pass ends. It takes longer while Delivery is stopped, the database is unreachable or slow, or the recovery thread is delayed or its pass fails; the next pass that succeeds recovers the run.
  - **This is at-least-once delivery, not exactly-once:** if Delivery stops after the destination processed a request but before the outcome was stored, the destination receives the webhook again. An interrupted attempt uses up none of the allowed ones, but a run interrupted 10 times ends `FAILED` (TD-37).
- **Time:** the claim, the lease, its expiry and the deferral all use the service's clock, as S7 does when it creates a run. V1 runs one Delivery per database.
- **Stopping** ends claiming at once and waits up to 15 s for requests in flight to finish and be recorded. Workers still sending then are interrupted: their exchanges are cancelled, nothing is recorded, and their runs are recovered once their leases expire, after the next start.
- **Logs:** `Webhook delivered`, `Webhook not delivered; it will be sent again`, `Webhook not delivered; the run has ended`, `Run has no destination yet; it waits without an attempt`, `Attempt outcome not stored; the run is sent again once its lease expires`, `Attempt outcome discarded; lease recovery had already interrupted the attempt` and `Run recovered after its lease expired; …` carry `runId`, `eventId`, `attempt`, and `outcome`, `statusCode`, `durationMillis` and `errorDetail` where known, with the event's `correlationId`, set for that run only and removed afterwards. They never carry the destination, a header, the body, the response or an exception message. The stored response headers and excerpt are what the destination sent; S9 masks sensitive values when it shows them.

| Setting | Default | Meaning |
| --- | --- | --- |
| `HOOKFERRY_DELIVERY_WORKERS` | `16` | Runs sent at the same time, 1 to 16. Each holds one webhook's body in memory: 16 bodies of 8 MiB were measured to fit the heap of the 512 MiB container, but with little left for a queue of such messages, so give Delivery more memory (`HOOKFERRY_DELIVERY_MEMORY`) if Ingestion accepts bodies that large |
| `HOOKFERRY_DELIVERY_LEASE` | `60s` | How long a claimed run may stay `IN_PROGRESS`; at least 60 s, the longest timeout of an endpoint plus 30 s |
| `HOOKFERRY_DELIVERY_RETRY_DELAYS` | `10s,1m,5m,30m,2h,6h,4h` | The waits between a run's attempts, 1 to 19, together at most 72 h; the last repeats |
| `HOOKFERRY_DELIVERY_ALLOWED_HOSTS` | empty | Exact hosts attempts may call, comma-separated |
| `hookferry.dispatcher.poll-interval` | `250ms` | How long an idle worker waits |
| `hookferry.dispatcher.recovery-interval` | `15s` | Time between two lease recoveries, at most the lease |
| `hookferry.dispatcher.missing-destination-delay` | `60s` | How long a run without a destination waits |
| `hookferry.dispatcher.shutdown-timeout` | `15s` | How long stopping waits for requests in flight |

See the attempts, with the stack, Management, Ingestion and Delivery running:

```bash
webhook -H 'Content-Type: application/json' --data-binary @sample.json
compose_psql -d hookferry_delivery -c 'select r.status, a.attempt_number, a.outcome, a.status_code, a.duration_ms, a.error_detail from delivery_run r join delivery_attempt a using (run_id) order by a.started_at desc limit 5'
curl -s http://127.0.0.1:8099/__admin/requests             # what the test destination received
```

Tests use WireMock and a plain socket server as destinations, with PostgreSQL from the pinned image (Testcontainers), and switch the dispatcher off (`hookferry.dispatcher.auto-startup=false`) except where they start it. The failures they show are real: refused connections, delayed headers, slowly dribbled and oversized bodies, connection resets, a self-signed certificate, rows locked by a concurrent transaction, triggers that make a claim or a record fail, and a restart after a stop that interrupted a request. Only the clock is a test double, so leases expire when a test says.

### Delivery: query API

Delivery shows the stored webhooks, with every run and attempt, to the Operations app: `GET /api/delivery/events?limit=50` lists the newest events with their latest run, and `GET /api/delivery/events/{eventId}` returns one with its headers, query string, body, runs and attempts. `POST /api/delivery/events/{eventId}/reveal` (M1-7) answers the values the detail masks, unmasked, and logs who asked, never a value. The contract, every field and the masking rules: [docs/api/delivery-query-api.md](docs/api/delivery-query-api.md). The OpenAPI 3.1 document is served at `/v3/api-docs` and `/v3/api-docs.yaml`, with no Swagger UI.

- **The operator's token only** (M1-4, [ADR 0010](docs/adr/0010-service-accounts-for-the-internal-api.md)): Delivery is an OAuth2 resource server, stateless and deny-by-default. The API and its OpenAPI documents need a Keycloak access token signed by the realm's key (from `HOOKFERRY_JWK_SET_URI`), from the issuer `HOOKFERRY_ISSUER_URI`, for the audience `hookferry-delivery`, unexpired (30 s of skew), and with the realm role `hookferry-admin`. That is the operator's token, which the BFF relays; a service account's names only Management. No token or an invalid one gets 401 `unauthenticated`, a valid one without the role 403 `forbidden`, and keys that cannot be fetched 503 `token-keys-unavailable`. Open without a token: health and the RFC 9728 metadata. Every other path is refused. Delivery still listens on loopback when run on this machine, and the edge never routes it or the API document (TD-46). No CORS.
- **Masking:** `Authorization` keeps only a known scheme (`Bearer ***`); cookies, URL-valued headers (`Location`, `Referer` and others) and headers or query parameters whose names hold `token`, `secret`, `password`, `signature`, `apikey`, `session` or `auth` (and the exact query names `key`, `sig`, `code`) are masked, and so are the header names listed in `HOOKFERRY_MASKED_HEADERS` (M1-7); query names and values are checked at up to three levels of percent-encoding. A query string that cannot be classified is masked whole. This is a name-based heuristic: it cannot find every secret, and **bodies and response excerpts are never masked**. Stored data never changes.
- **Bytes:** a body or excerpt comes back as UTF-8 text when it is strict UTF-8 without a NUL, otherwise in base64; decoding gives back exactly the stored bytes.
- **Reads:** one SQL statement for the list, three for the detail in one read-only `REPEATABLE READ` transaction, so the detail is one snapshot even while the dispatcher records an attempt. Flyway V4 adds the two indexes they use. Masking and encoding happen after the connection is released. Nothing locks a row or calls another service.
- **Errors** are Problem Details with a correlation ID: `401 unauthenticated`, `403 forbidden`, `503 token-keys-unavailable`, `400 invalid-limit`, `invalid-cursor` or `invalid-event-id`, `404 event-not-found`, `503 storage-unavailable` when the database is unreachable, otherwise `500`. Every answer carries `Cache-Control: no-store`, except requests Tomcat refuses before any filter runs, such as an encoded slash in the path.
- **Limits:** no cursor yet (TD-42); a detail holds the whole body, up to about 12 MiB for older events, and every attempt (TD-43, TD-44).

With Delivery running and some webhooks delivered, the dashboard's Operations app shows them through the BFF. Called directly, Delivery answers 401 without the operator's token:

```bash
curl -s -i 'http://127.0.0.1:8093/api/delivery/events?limit=5'   # 401 unauthenticated
curl -s http://127.0.0.1:8093/actuator/health                     # open
```

Tests run against PostgreSQL from the pinned image (Testcontainers), with tokens signed by a key made for the run and a WireMock key set: every bad token, a service account's, one without the role, and every path without a rule. They count every SQL statement, check query plans on 20,000 events, pause the detail between two statements while another transaction records the run (and show that `READ COMMITTED` would mix the two states), validate each answer against the generated API document, and check that no secret reaches an answer, a problem or the logs.

### BFF: sign-in, sessions and pass-through to Delivery

The BFF signs the operator in through Keycloak and keeps the session in Redis (M1-3, [ADR 0009](docs/adr/0009-the-bff-signs-the-operator-in-with-sessions-in-redis.md)), and relays the dashboard's two Delivery routes, `GET` and `HEAD` on `/api/delivery/events` and `/api/delivery/events/{eventId}`, to Delivery's query API (M1-1) with the operator's access token (M1-4).

**Sign-in.** All under `/api/`, the only prefix the edge sends to the BFF:

| Method and path | What |
| --- | --- |
| `GET /api/auth/login?returnTo=<path>` | Redirects to Keycloak's sign-in (authorization code, PKCE `S256`, state and nonce). `returnTo` must be a plain dashboard path; anything else becomes `/`. |
| `GET /api/auth/callback` | Keycloak sends the browser back here. The BFF exchanges the code, keeps the tokens in the session, and redirects to `returnTo`, or to `/login?error=provider-unavailable`, `sign-in-failed` or `session-store-unavailable`. |
| `GET /api/session` | `{ "username": "...", "roles": [...] }`, or 401 Problem Details `unauthenticated`. Never a token. |
| `POST /api/auth/logout` | Needs `X-XSRF-TOKEN`. Ends the session, deletes the cookie, ends the Keycloak session back-channel, and answers `{ "providerSignedOut": true }` (`false` if Keycloak could not be reached). |

- **Every other path needs a session:** without one, 401 Problem Details `unauthenticated`, never a redirect, and no session is created.
- **The session** is in Redis, behind the cookie `HOOKFERRY_SESSION` (`HttpOnly`, `SameSite=Lax`, `Path=/`; `Secure` with `HOOKFERRY_COOKIE_SECURE=true`, once there is TLS). It ends after 30 minutes unused (`HOOKFERRY_SESSION_IDLE_TIMEOUT`) or 8 hours after sign-in (`HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT`), and survives a restart of the BFF.
- **CSRF:** every `POST`, `PUT`, `PATCH` and `DELETE` needs the header `X-XSRF-TOKEN` with the value of the cookie `XSRF-TOKEN`; without it, 403 Problem Details `csrf-token-invalid`.
- **Redis down:** the API answers 503 `session-store-unavailable`, and sign-in redirects to `/login?error=session-store-unavailable`. The BFF stays up (its readiness reports Redis; its liveness does not) and recovers by itself. Restarting Redis signs everyone out.
- **Keycloak down:** sign-in redirects to `/login?error=provider-unavailable`; existing sessions keep working while their access token is valid, then the API answers 503 `provider-unavailable` (below). The BFF starts without Keycloak: it builds Keycloak's addresses from `HOOKFERRY_ISSUER_URI` and fetches nothing at start.
- **Settings:** `HOOKFERRY_BFF_CLIENT_SECRET` (required: without it the BFF does not start), `REDIS_PASSWORD`, `HOOKFERRY_REDIS_HOST` (default `127.0.0.1`), `HOOKFERRY_ISSUER_URI` and `HOOKFERRY_DASHBOARD_URL` (default `http://hookferry.localhost:8080…`).

**Pass-through to Delivery,** at `HOOKFERRY_DELIVERY_URL` (default `http://127.0.0.1:8093`), with a session whose user has the realm role `hookferry-admin`:

- **The role:** the BFF checks it itself, from the session, and answers 403 `forbidden` without calling Delivery when it is missing.
- **The token:** the session's access token, refreshed with its refresh token when it expires within 60 s and saved back to the session. Keycloak refusing the refresh (the user's Keycloak sessions ended) ends the BFF's session too: 401 `unauthenticated`, and the Shell shows its sign-in page. Keycloak unreachable: 503 `provider-unavailable`, and the session is kept. No token ever reaches the browser or a log.
- **What Delivery gets:** a new request on the route's own URL, never the path the client sent. It carries the list's query string unchanged, the client's `Accept`, the correlation ID and `Authorization: Bearer` with the operator's access token. Cookies, the client's own `Authorization`, `Forwarded`, `X-Forwarded-*` and every other header stay behind.
- **What the client gets:** Delivery's status, `Content-Type`, `Content-Length` and body, streamed as they arrive, plus the BFF's own `X-Correlation-ID` and `Cache-Control: no-store`. Delivery's errors pass through unchanged.
- **Refused without reaching Delivery:**
  - any other path: `404`;
  - an event ID that is not letters, digits and hyphens: `404`;
  - any other method: `405`, `OPTIONS` included (TD-59);
  - a path with a semicolon: `400`, from Spring Security's firewall;
  - a query string that is not percent-encoded: `400 invalid-query-string`.
- **Delivery failing:**
  - `502 upstream-unavailable` when Delivery cannot be reached;
  - `504 upstream-timeout` when it sends no status line within 30 s, a deadline that also bounds the body;
  - a body that breaks off after its status was sent on, or is still unfinished at that deadline, closes the client's connection: the client sees the answer fail, never a shorter body that looks whole. Both are logged as `broken-off`.
- **Logs:** one line per relayed request: route name, method, status, duration, outcome, whether the token was refreshed first (`tokenRefreshed`) and correlation ID. Never the path, query string, headers, token or body.
- **Known limits:** the 30 s deadline can cut a large event detail off for a client that reads it slowly (TD-61); Delivery logs no line for the queries it answers (TD-60); HookFerry-Frontend's development servers still call Delivery directly, not the BFF (TD-57).

Run on this machine, the BFF needs Delivery, Redis and Keycloak: start them with `--profile app` and the development file (Redis on `127.0.0.1:6379`), and give it the same `HOOKFERRY_BFF_CLIENT_SECRET` and `REDIS_PASSWORD` as `deploy/.env`. Sign in through the edge, on <http://hookferry.localhost:8080>, where Keycloak's issuer and the cookie's host agree.

The tests stand a WireMock in for Keycloak's realm (an ID token signed by a key made for the run, its token endpoint for the refresh, refusing it or down) and for Delivery, and run Redis from its pinned image with Testcontainers.

In containers, the edge sends every `/api/` path on the dashboard listener to the BFF, and Delivery is no longer on the edge network: the BFF is the only way from the dashboard to Delivery ([What the edge does](#what-the-edge-does)).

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
- It never overwrites an existing `deploy/.env`. PostgreSQL keeps the credentials it was initialised with, so a new `.env` would lock the services out of the existing data.
- RabbitMQ instead sets its users and passwords from `deploy/.env` at every start (TD-50): the administrator, and `management_svc`, `ingestion_svc` and `delivery_svc`, each allowed only its own exchanges and queues. Its passwords must be letters and digits only (the generated ones are), because they are written into RabbitMQ's JSON definitions. An existing `deploy/.env` needs `MANAGEMENT_RABBITMQ_PASSWORD`, `INGESTION_RABBITMQ_PASSWORD` and `DELIVERY_RABBITMQ_PASSWORD`, which the next command adds; without them Compose refuses to start the stack. The services no longer read `RABBITMQ_DEFAULT_USER` and `RABBITMQ_DEFAULT_PASS`.
- Never paste `deploy/.env` into an issue, a log or a chat.
- It also generates `HOOKFERRY_INSTALLATION_KEY` (M1-8), with which Management and Delivery encrypt the ingest tokens and destinations they store (ADR 0014). Back `deploy/.env` up with the database backups and never change the key: with another key, neither service can read its endpoints (`SecretUnreadableException` names both key IDs, never a value), and a lost key cannot be recovered. The upgrade to M1-8 encrypts the stored rows once and cannot be undone: back the databases up first, and roll back by restoring that backup.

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
- Since S13, every container's log is rotated and RabbitMQ runs as its own user (`100:101`, TD-41), so the next `up` recreates `postgres`, `rabbitmq` and `test-destination`. Their volumes and data stay. A bind mount used instead of the `rabbitmq-data` volume must belong to `100:101`.
- The development file sets the seed's variables for Management in containers, and Compose resolves every service's variables, even those of the `app` profile that is not started. So `HOOKFERRY_DEV_SEED_TOKEN` must be set even when only the infrastructure runs; `.env.example` has had it since S3.
- **Reset, which deletes every stored event and message:** `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml down -v` removes the volumes `hookferry_postgres-data` and `hookferry_rabbitmq-data`. Only then do PostgreSQL (through `deploy/postgres/init/`) and RabbitMQ take new credentials from `deploy/.env`.

### 3. Connect

- PostgreSQL, from a local `psql`: `psql "host=127.0.0.1 port=5433 dbname=hookferry_ingestion user=ingestion_svc"`, with the password `INGESTION_DB_PASSWORD` from `deploy/.env`. Or open a superuser shell in the container: `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec postgres psql -U postgres`. That needs no password, because the image trusts connections made inside the container; every connection from outside it needs its password.
- RabbitMQ management UI: <http://127.0.0.1:15672>, with `RABBITMQ_DEFAULT_USER` and `RABBITMQ_DEFAULT_PASS` from `deploy/.env`.
- Test destination: `curl -X POST http://127.0.0.1:8099/hook -d '{}'`, then `curl http://127.0.0.1:8099/__admin/requests`.

In PowerShell, run the same `docker compose` commands and use `curl.exe`. The `.env` step needs Git Bash.

## Run everything in containers

The `app` profile runs the three services, the BFF (M1-1), the Shell, Operations, Management's UI (M1-5), an Nginx edge in front of them (S13), Keycloak (M1-2) and Redis (M1-3): since M1-4 they are one stack, and the `auth` profile is gone. The decision, its trade-offs and the evidence are in [ADR 0005](docs/adr/0005-containers-and-the-nginx-edge.md); the BFF's place in front of Delivery is proposed in [ADR 0007](docs/adr/0007-the-bff-relays-the-dashboard-api-to-delivery.md).

**Requirements:**
- Docker Engine 25 or later with Docker Compose 2.23.1 or later: RabbitMQ's definitions are a Compose config with inline `content` (TD-50), read from 2.23.1 on, and the health checks use `start_interval` (2.20.2). On Linux, use Engine 28 or later: Docker's 28.0 release notes say earlier versions let other hosts on the local network reach ports published on `127.0.0.1`. Checked with Docker Desktop on Windows (Engine 28.3.0, Compose 2.38.1), and on Linux by CI's `stack` job (S14).
- The Shell, Operations and Management UI images, built in [HookFerry-Frontend](https://github.com/dinhductai/HookFerry-Frontend) (its README) from its S13 revision or later (Management's UI from M1-5, `970cc25`; from M1-7, `8c66ca0` or later, which reads the write-only destination and reveals masked values; from M1-9, `a5410f6` or later, which shows the pending-ingestion banner; from M1-12, `453d1e7` or later, which pages the event list; from M2-1, `a7e0a37` or later, which knows exhausted runs and the next attempt's time; from M2-2, `c3cff5b` or later, which edits an endpoint's delivery settings): `hookferry-shell:local`, `hookferry-operations:local` and `hookferry-management-ui:local` (`hookferry-management` is the Management service). Compose never pulls or builds them (`pull_policy: never`), and a missing image stops it with an error. Images built before S13 (S11, S12) also run, but they write every request line, query string included, to Nginx's default access log; what this section says about logs holds only for S13 images. Compose cannot tell which revision an image was built from.
- Port 8080 free. The S11 spike stack uses it: stop it with `docker compose -p hookferry-spike down`, which needs no Compose file (HookFerry-Frontend removed `spike/` in S13).

```bash
# Build the service and BFF images from this checkout and start everything, with the development seed
docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml --profile app up -d --wait

# Open the dashboard: http://hookferry.localhost:8080/operations (sign-in and the services' tokens need install.sh, below)
# Send a webhook to the seed endpoint through the edge. As in Ingestion's section, the token reaches curl on standard
# input, in a curl config line, never in an argument or a shell variable.
sed -n 's#^HOOKFERRY_DEV_SEED_TOKEN=\(.*\)#url = "http://127.0.0.1:8081/hooks/\1"#p' deploy/.env |
  curl -s -K - -H 'Content-Type: application/json' --data-binary '{"hello":"edge"}'   # {"eventId":"…"}
```

| Published on this machine | What |
| --- | --- |
| `127.0.0.1:8080` (`HOOKFERRY_DASHBOARD_PORT`) | The dashboard: Shell, Operations, and the API through the BFF |
| `127.0.0.1:8081` (`HOOKFERRY_WEBHOOK_PORT`) | Webhooks: `POST /hooks/<token>` |
| The four infrastructure ports above | Only with `docker-compose.dev.yml` |

- No service publishes a port. To reach one for debugging: `docker compose -f deploy/docker-compose.yml -f deploy/docker-compose.dev.yml exec delivery-service wget -qO- http://127.0.0.1:8080/actuator/health`.
- `pull_policy: build`: every `up` rebuilds the service and BFF images from the checkout; BuildKit's cache makes an unchanged rebuild quick. Images are tagged `hookferry-<service>:local` (`hookferry-bff:local` for the BFF); `HOOKFERRY_<SERVICE>_IMAGE` changes the name.
- **Three ways to run:** infrastructure only, for runs from the IDE (without `--profile app`, as in [Local infrastructure](#local-infrastructure)), plus Keycloak for the services' tokens since M1-4 (`--profile app up -d --wait keycloak`, which starts only Keycloak and its database step); everything with the development file (above); or everything without it, as an install would: `docker compose -f deploy/docker-compose.yml --profile app up -d --wait`. That runs no seed and no test destination, and publishes only the edge's and the admin console's ports. [`docs/install.md`](docs/install.md) is the guide for it.
- Nothing is public. On a VPS, reach the dashboard through an SSH tunnel (`ssh -L 8080:127.0.0.1:8080 <vps>`). Since M1-3 the dashboard's API needs a session, but roles are checked only from M1-4, and nothing is published before TLS and the release hardening (M1-8).
- **Upgrading from M1-3:** drop `--profile auth` from your commands; add `HOOKFERRY_INGESTION_CLIENT_SECRET` and `HOOKFERRY_DELIVERY_CLIENT_SECRET` to `deploy/.env` (the command in [Create `deploy/.env` once](#1-create-deployenv-once) does it) and run `install.sh` again ([Keycloak](#keycloak)). `HOOKFERRY_INTERNAL_TOKEN` is no longer read and can be deleted. Until `install.sh` has run, the services start but their configuration sync fails with `TOKEN_UNAVAILABLE`.

### What the edge does

**8081, webhooks.** Only `POST /hooks/<token>`, the token being 43 to 64 letters, digits, `-` or `_`, reaches Ingestion; another method gets 405 with `Allow: POST`, any other path 404.
- The raw path is checked before routing: a `%`, `//`, a `.` or `..` segment, `;` or `\` gets 404, and nothing is stored. The request target, query string included, reaches Ingestion exactly as sent.
- **The body limit is 1 MiB, fixed in the edge:** 1,048,576 bytes are accepted, one more gets 413, with `Content-Length` or chunked. Raising `HOOKFERRY_INGESTION_MAX_BODY_BYTES` has no effect through the edge. The whole body is read into memory before Ingestion is contacted, never into a file.
- A webhook is sent to Ingestion once and never retried by the edge. A 504 does not mean it was not stored: Ingestion may still commit it (TD-23), and the provider's retry then stores it twice.

**8080, the dashboard,** only for `Host` `localhost`, `127.0.0.1` or `hookferry.localhost` (any port; another `Host` gets 404, against DNS rebinding), and only `GET` and `HEAD` (405 with `Allow: GET, HEAD` otherwise):
- every `/api/…` path goes to the BFF, streamed (M1-1), with `POST` (M1-3), `PATCH` and `DELETE` (M1-5) allowed as well (405 with `Allow: GET, HEAD, POST, PATCH, DELETE` otherwise). The BFF checks the session and the CSRF token, relays its routes to Delivery and Management, and answers any other path with its own 404 ([BFF](#bff-sign-in-sessions-and-pass-through-to-delivery));
- a page (not `/api/`, `/auth/` or `/apps/`) opened as `localhost` or `127.0.0.1` is redirected (302) to `hookferry.localhost`, path and query kept: the session cookie and Keycloak's issuer belong to that name (M1-3). `/api/` answers on all three;
- `/apps/operations/…` goes to Operations and `/apps/management/…` to Management's UI (M1-5), with the prefix removed;
- `/auth/realms/hookferry/…` goes to Keycloak (M1-2), with `POST` allowed as well (405 with `Allow: GET, HEAD, POST` otherwise), and `/auth/resources/…` too; every other `/auth` path gets 404, Keycloak's admin console, master realm, health and metrics included ([Keycloak](#keycloak));
- `/api` itself, `/api/…` in any other letter case, and every `/internal`, `/actuator`, `/v3`, `/hooks`, `/error` and `/apps` path, in any letter case, get 404;
- everything else goes to the Shell, deep links included.

**Errors.** Everything the edge refuses or cannot forward gets Problem Details (`application/problem+json`, `type` `urn:hookferry:problem:<name>`, no path, query or address): `bad-request` (400), `not-found` (404), `method-not-allowed` (405), `payload-too-large` (413), `uri-too-long` (414), `request-header-too-large` (431), `edge-error` (500), `not-implemented` (501, an unknown `Transfer-Encoding`), `upstream-unavailable` (502, 503: the service is down), `upstream-timeout` (504), `http-version-not-supported` (505). The services' and the BFF's own answers, Problem Details or not, pass through unchanged. The BFF's 502 and 504, when Delivery fails, use the same two types with a `correlationId`; the edge's own never have one. Three cases get no Problem Details: a client that stops sending for 10 s gets no answer (the connection is closed); a header name Tomcat refuses (a UTF-8 name, for example) gets Tomcat's HTML 400, as without the edge; and a failure after the response headers were sent cuts the response.

**Timeouts** are inactivity timeouts, not limits on a whole request: 10 s between two reads from a client, 2 s to connect to a service, 60 s between two reads from it. On the webhook listener, one client may hold 10 connections and send 50 requests a second, with bursts of 100; more gets 429 (TD-54). That is no protection against a denial of service.

**Source address and stored headers.** The edge replaces `X-Forwarded-For` with the address it saw and sets `X-Forwarded-Proto`; Ingestion trusts them from the edge's fixed address only (`HOOKFERRY_EDGE_ADDRESS`), so a client cannot choose the stored address, and neither can another container. On Docker Desktop, requests from this machine reach the edge from its network's gateway, so that is the stored address; other Docker setups may differ. Compared with a request sent straight to Ingestion, an event received through the edge stores:
- no `X-Forwarded-For` (Tomcat consumes it), and `X-Forwarded-Proto` set by the edge;
- no `X-Forwarded-Host` or `X-Forwarded-Port`, which the edge removes;
- no `Connection` header, and a `Content-Length` even for a chunked body, because the edge sends the body it buffered;
- `Host`, every other header and the header names Nginx would otherwise drop (a dot, a plus sign, an underscore) as sent;
- a header line without a colon as a header with an empty value, where Tomcat alone answers 400 (TD-47).

**Logs.** One JSON line per request: listener, method, a fixed route label (`webhook`, `api`, `auth-login` for the BFF's sign-in paths, `session` for `/api/session`, `operations`, `shell`, `auth`, `auth-resources` or `refused`; `api` was `delivery-api` before M1-1), status, sizes, durations, the client address and the correlation ID a service answered with. Never a path, query string, header or credential. Nginx's own messages are kept at `crit` only, because at `error` it quotes the request line, token and query string included; that reduces what is written, it does not redact it. The Shell and Operations log no requests, in images built from HookFerry-Frontend's S13 revision or later.

**Networks.** PostgreSQL, RabbitMQ, Management and Delivery are on Compose's `default` network only; the Shell and Operations on the `edge` network only; Ingestion and the BFF on both. Since M1-1 only the BFF, among the containers on the edge network, reaches Delivery. This separates by membership only, not by authorization: every container on a network can reach the others on it directly, whatever the edge routes, so the Shell can reach Ingestion's and the BFF's Actuator endpoints, and through the BFF Delivery's two query routes, and the BFF can reach PostgreSQL, RabbitMQ and Management without credentials for them (TD-58). The stack run checks that the edge and the Shell get no TCP connection to Delivery's address (E7). `HOOKFERRY_EDGE_SUBNET`, `HOOKFERRY_EDGE_IP_RANGE` and `HOOKFERRY_EDGE_ADDRESS` move the edge network if its subnet collides with one on this machine; the address must stay outside the range. `python deploy/verify/verify_stack.py preflight --edge-subnet <a /28>` checks a subnet first, creating nothing: it exits 2 if the subnet overlaps a Docker network or, on Linux, a host route (TD-49).

### Stop, and replace one container

- `docker compose … stop` (or `down`) stops the edge first, so no new request reaches a stopping service; then the Shell, Operations, the BFF and the services, which get 60 s each (Delivery waits up to 15 s for deliveries in flight); then Management, RabbitMQ and PostgreSQL.
- `docker compose … stop delivery-service` stops Delivery alone: the edge and the BFF keep running, and the BFF answers 502 for its routes until Delivery is back, or 504 after its 2 s connect timeout while it still holds the stopped container's address. After Delivery is recreated at another address, the BFF keeps trying the old one until its JVM looks the name up again; it needs no restart. In two stack runs (D8) it relayed again about 25 s after the recreation began, 10 to 13 s after the new Delivery first answered.
- The edge gets 15 s. That does not cover a request waiting on a slow service (up to 60 s): it is cut when the edge is killed, and Ingestion may still store it.
- **One app alone,** for example a new Operations build: `HOOKFERRY_OPERATIONS_IMAGE=hookferry-operations:<tag> docker compose … --profile app up -d --no-deps --wait operations`. The Shell and the edge keep running; the edge finds the new container within 5 s, and the next page load uses the new remote. A tab opened before may fail to load a chunk the new build no longer has; reloading it fixes that. A service is replaced the same way (`up -d --no-deps --wait delivery-service`).

### Keycloak

M1-2 adds Keycloak 26.8.2 ([ADR 0008](docs/adr/0008-keycloak-in-the-auth-profile-behind-the-edge.md)), M1-3 Redis for the BFF's sessions and the dashboard's sign-in ([ADR 0009](docs/adr/0009-the-bff-signs-the-operator-in-with-sessions-in-redis.md)), and M1-4 the service accounts whose tokens Management's internal API requires ([ADR 0010](docs/adr/0010-service-accounts-for-the-internal-api.md)). Since M1-4 they run in the `app` profile with everything else.

- **`deploy/.env`** needs `KEYCLOAK_DB_PASSWORD` (M1-2), `REDIS_PASSWORD` and `HOOKFERRY_BFF_CLIENT_SECRET` (M1-3), and `HOOKFERRY_INGESTION_CLIENT_SECRET` and `HOOKFERRY_DELIVERY_CLIENT_SECRET` (M1-4). The three client secrets have letters, digits, `-` and `_` only, at least 32 characters, and must differ. The command in [Create `deploy/.env` once](#1-create-deployenv-once) adds them to an existing file. Without its client secret the BFF, Ingestion or Delivery does not start; without the Redis password Redis does not.
- **Install, and again after every update or change to these values,** from the repository root in Git Bash, with the Compose command of the stack after the script's name:

  ```bash
  deploy/keycloak/install.sh docker compose -f deploy/docker-compose.yml --profile app
  ```

  It starts Keycloak, creates its database `hookferry_keycloak` (owned by `keycloak_svc`, which no other role can open) and the realm `hookferry`, then, once, creates the administrator `hookferry-admin` in the master realm and the dashboard user `operator` (`HOOKFERRY_DASHBOARD_USERNAME`) in the realm `hookferry`, each with a one-time password. **Each password is printed once, to that terminal, and stored nowhere:** the administrator signs in on <http://127.0.0.1:8180/auth/admin/>, the dashboard user on <http://hookferry.localhost:8080>, and Keycloak asks each for a new one of at least 12 characters. At every run, the script also sets the master realm's sign-in address to the admin port (without it, the administrator's sign-in form would post to the dashboard's address, where the edge refuses the master realm), the BFF's client secret, redirect URI and roles, the service accounts' secrets, the realm's access tokens to 5 minutes and its SSO timeouts to the BFF's session timeouts (`HOOKFERRY_SESSION_IDLE_TIMEOUT` and `HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT`, 30 minutes idle and 8 hours at most unless set), and turns off Keycloak's "verify profile" step, which would ask for an email address and a name; it never changes an existing account. Each run stops and starts Keycloak once, for a temporary bootstrap account it deletes at the end (TD-71). There are no default credentials: until the script runs, Keycloak has no account at all.
- The `keycloak-database` service runs and exits before each start of Keycloak; `ps` shows it as exited.
- **While Keycloak is down,** webhooks are still accepted and delivered: Ingestion and Delivery start, keep running and use their configuration replicas, and only their sync fails, with `TOKEN_UNAVAILABLE`, until Keycloak is back. Management answers the internal API with 503 `token-keys-unavailable` when it needs the realm's keys and cannot fetch them. The dashboard's sign-in needs Keycloak.
- **Addresses.** The issuer is `http://hookferry.localhost:8080/auth/realms/hookferry` (the dashboard's port). Browsers resolve `*.localhost` to this machine; containers on the edge network reach the edge under that name. The admin console listens on `127.0.0.1:8180` only (`HOOKFERRY_KEYCLOAK_ADMIN_PORT`), never through the edge.
- **Protection.** Both realms lock an account for a while after 5 failed sign-ins and require passwords of 12 to 128 characters; the realm `hookferry` has no self-registration and no password reset by email.
- **Redis** keeps nothing on disk, needs its password, refuses new sessions when its 48 MiB are full (`noeviction`), and is published on `127.0.0.1:6379` by the development file only (`HOOKFERRY_REDIS_PORT`).
- **Limits.** Apart from what `install.sh` sets, a change to `deploy/keycloak/realm/hookferry.json` reaches only new installs (TD-63). `HOOKFERRY_DASHBOARD_PORT` may not be 8079 or 8081 (TD-66). Every `up` recreates Keycloak, keeping its data (TD-64). A lost password is recovered as Keycloak documents it: with Keycloak stopped, `kc.sh bootstrap-admin user` creates a temporary administrator who can set a new one. [`docs/install.md`](docs/install.md#7-lost-passwords) has the steps.

### Verify the whole stack

[`docs/walking-skeleton.md`](docs/walking-skeleton.md) is the runbook for the 15 demonstration steps, by hand and automated, with recorded results. One command builds every image, starts a disposable copy of the stack beside any other, checks it, and removes only what it created (Python 3.10 or later, standard library only):

```bash
python deploy/verify/verify_stack.py run --frontend ../HookFerry-Frontend
```

The frontend checkout must be at the revision in `deploy/verify/frontend-revision`. `--phases crash`, which runs only when named, accepts 1,000 webhooks while it kills Ingestion, Delivery and RabbitMQ in turn, and checks that none is lost ([results](docs/release/m1-release-check.md)).

### Logs and metrics (observability profile)

Off by default (M1-10). Add the profile to see the services' logs and metrics in Grafana:

```bash
docker compose -f deploy/docker-compose.yml --profile app --profile observability up -d
```

- **Grafana** at `http://127.0.0.1:3000` (`HOOKFERRY_GRAFANA_PORT`), read-only for anonymous viewers, with no sign-in. The *HookFerry* dashboard shows the outbox's waiting webhooks and the oldest one's age, delivery outcomes, RabbitMQ's queue depth and configuration sync failures. In Explore, `{service=~".+"} |= "<correlation ID>"` finds one webhook's logs in every service.
- **Alloy** reads this project's container logs through the Docker socket, mounted read-only. It masks ingest tokens in `/hooks/` paths and `Authorization`, `Cookie` and token values, then sends the lines to **Loki** labelled with the service and level only. Logs are kept for 7 days.
- **Prometheus** scrapes each service's `/actuator/prometheus` and RabbitMQ's queue metrics every 15 s, keeping 7 days. Labels come from fixed sets (outcome, reason, queue): never an ID.
- No product service depends on the profile: `docker compose --profile observability stop` changes nothing for webhooks. Each of the four containers is limited to 256 MiB.

### Service discovery (discovery profile)

Off by default (M1-11). The services then call each other at the static URLs Compose gives them. To route through Eureka instead, set `HOOKFERRY_DISCOVERY_ENABLED=true` in `deploy/.env`, then add the profile:

```bash
docker compose -f deploy/docker-compose.yml --profile app --profile discovery up -d
```

- **discovery-server** is a single Eureka registry on the Compose network, never published and without a dashboard.
- Each service registers by address. The BFF's relays and the configuration syncs from Ingestion and Delivery go through LoadBalancer, which picks a registered instance for each call. Keycloak calls never do.
- With two Management instances (`--scale management-service=2`), calls spread across both. If Eureka stops, the services keep using the registry they last fetched, and webhooks keep flowing.
- Only Management is meant to be scaled: V1 runs one Delivery dispatcher, because per-endpoint concurrency limits are held per instance.

### Memory

| Container | Limit (variable) |
| --- | --- |
| Management, Ingestion, Delivery, BFF | 512 MiB each (`HOOKFERRY_<SERVICE>_MEMORY`, `HOOKFERRY_BFF_MEMORY` for the BFF); the JVM heap is 60 % of it |
| Edge | 128 MiB (`HOOKFERRY_EDGE_MEMORY`) |
| Keycloak | 768 MiB (`HOOKFERRY_KEYCLOAK_MEMORY`); about 500 MiB idle on 5 Dec 2026 |
| Shell, Operations | 64 MiB each |
| PostgreSQL, RabbitMQ | No limit in S13 |

Measured on Docker Desktop on 3 Dec 2026, idle: each service 180 to 240 MiB, the edge 5 MiB, the Shell and Operations 8 MiB each, PostgreSQL and RabbitMQ about 110 MiB each. ADR 0005 lists the measurements under load, and the [Milestone 1 release check](docs/release/m1-release-check.md) those of each profile: 1.7 GiB for `app`, 2.2 GiB with `observability`, 2.3 GiB with `discovery` and a second Management.

## Continuous integration

GitHub Actions runs three jobs on every pull request and every push to `main` (`.github/workflows/ci.yml`):
- `build` runs `./mvnw verify`;
- `stack` builds every image, the Shell and Operations from the pinned HookFerry-Frontend revision, and runs `deploy/verify/verify_stack.py` on Linux ([ADR 0006](docs/adr/0006-verify-the-container-stack-in-ci-with-a-committed-script.md)). It checks the files and API answers the dashboard is built from, not how a browser renders them;
- `python-minimum` runs the verification script's unit tests and `pins` on its minimum, Python 3.10.

Dependabot proposes updates of the pinned actions and of the Docker and Compose images, each reviewed and merged by hand ([`quality-tooling.md`](docs/engineering/quality-tooling.md)).

## Contributing

Engineering conventions are in [`CLAUDE.md`](CLAUDE.md) and [`.claude/skills/`](.claude/skills); tooling decisions are in [`docs/engineering/quality-tooling.md`](docs/engineering/quality-tooling.md). Accepted shortcuts and open review findings are tracked in [`docs/engineering/tech-debt.md`](docs/engineering/tech-debt.md).
