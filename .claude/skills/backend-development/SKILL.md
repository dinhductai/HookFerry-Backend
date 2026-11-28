---
name: backend-development
description: "Java 21 and Spring Boot 4 conventions for HookFerry services: structure, constructor injection, records and validation, transactions, JdbcClient and Flyway, RFC 9457 errors, structured logging and correlation IDs, RabbitMQ messaging and idempotency. Use when writing or changing Java code, SQL, migrations, configuration or messaging code in HookFerry-Backend."
---

# Backend development

## Structure

- Package root `io.github.dinhductai.hookferry.<service>`, grouped by feature: `ingestion.intake`, `ingestion.outbox`, `ingestion.config`.
- Inside a feature, adapters (controllers, listeners, clients) stay thin and call an application service, which uses repositories.
- Never import another service's classes. Services share only `contracts`: message records, exchange and queue names, JSON Schema.
- No Lombok: records cover DTOs, messages and configuration.

## Spring

- Constructor injection into `final` fields with a single constructor: no `@Autowired`, no field injection.
- Typed, validated configuration:

```java
@Validated
@ConfigurationProperties("hookferry.ingestion")
public record IngestionProperties(@NotNull DataSize maxBodySize, @NotNull Duration outboxPollInterval) {}
```

- Inject a `Clock` for time and an ID generator where tests need determinism; never call `Instant.now()` inside logic.
- No interface per class, no generic base repositories, no extra frameworks.

## Data access

- Use `JdbcClient` with named parameters and explicit SQL, mapping rows to records. No JPA or Hibernate.
- Flyway migrations live in `src/main/resources/db/migration/V<n>__<description>.sql`. Never edit an applied migration; add a new one.
- Add the indexes a query needs in the same migration, and cover them with an integration test.
- Use conditional updates for state changes, and check the affected row count:

```sql
update delivery_run set status = 'SUCCEEDED', finished_at = :now, lease_expires_at = null
where run_id = :runId and status = 'IN_PROGRESS' and lease_expires_at = :lease
```

## Transactions

- Put `@Transactional` on application-service methods, not on controllers or repositories.
- Keep transactions short. Never make an HTTP call, wait for a RabbitMQ confirm or call another service inside one.
- Durable acceptance: the event and the outbox row commit in one transaction, and the 200 is sent only after the commit.

## Errors (RFC 9457)

- Throw specific exceptions and map them once, in a `@RestControllerAdvice`, to `ProblemDetail`. Include a stable `type` (`urn:hookferry:problem:payload-too-large`), `title`, `status`, `detail` and a `correlationId` property.
- Never expose stack traces, SQL or internal hostnames.
- Don't swallow exceptions; log once, where the error is handled.

## Logging and correlation

- SLF4J, with Spring Boot's structured JSON console logging; put values in fields, not in the message text:

```java
log.atInfo().addKeyValue("messageId", messageId).log("Outbox record dispatched");
```

- Correlation ID in MDC key `correlationId`:
  - A servlet filter takes `X-Correlation-ID` if valid (at most 64 letters, digits, `-` or `_`), otherwise generates one, and echoes it in the response.
  - Ingestion stores it with the event and outbox record; the relay sends it as AMQP header `x-correlation-id`, with `traceparent`.
  - Consumers and background workers (relay, dispatcher, recovery job) set MDC from the stored or received value before work and clear it in `finally`.
- Never log bodies, secrets, tokens or sensitive headers. IDs go in log fields, never in metric labels.

## Messaging and idempotency

- Publish only through the outbox: durable exchange and queue, persistent messages, mandatory flag, publisher confirms and returns. Mark a record dispatched only on a positive confirm for a message that was not returned.
- Consume with manual acknowledgement after commit. Deduplicate on the Broker Message ID (`processed_message`). Reject malformed messages to the dead-letter queue; requeue transient failures after a backoff.
- Messages carry `schemaVersion`. Changes are additive, and consumers ignore unknown fields.
- Every message handler and scheduled job must be safe to run twice.

## Outbound HTTP to destinations

- Use a dedicated client: the JDK `HttpClient` in the skeleton, then Apache HttpClient 5 with a validating DNS resolver from M1-6.
- Never follow redirects, always set connect and request timeouts, and never forward trace or correlation headers.

## Checklist

- [ ] Constructor injection; records for DTOs, configuration and messages.
- [ ] Short, explicit transactions, with no remote I/O inside them.
- [ ] SQL parameterised; a migration added, never edited.
- [ ] Problem Details on every error path.
- [ ] The correlation ID appears in logs on the request, relay, consumer and worker paths.
- [ ] Handlers are idempotent, and tests cover a repeat.
