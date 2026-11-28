---
name: testing
description: "Backend testing conventions for HookFerry (JUnit Jupiter, AssertJ, Mockito, Testcontainers, WireMock): what to test at which level, naming, determinism, failure paths, commands and honest result reporting. Use when writing or changing tests, running test suites, or reporting test results in HookFerry-Backend."
---

# Testing (backend)

## Levels

| Level | Tools | Use for |
| --- | --- | --- |
| Unit | JUnit Jupiter, AssertJ, Mockito | Pure logic: classification, masking, validation, mapping |
| Integration | `@SpringBootTest` or `@JdbcTest` with Testcontainers (PostgreSQL, RabbitMQ) | SQL, migrations, transactions, outbox, consumers |
| Outbound HTTP | WireMock | Delivery attempts; the Management client |
| Contract | JSON fixtures in `contracts`, checked by producer and consumer tests | `event.accepted`, `endpoint.changed` |
| End to end | Scripted checks against Docker Compose (S14); Playwright later | The full flow |

Never replace PostgreSQL or RabbitMQ with H2 or an in-memory broker. `FOR UPDATE SKIP LOCKED`, constraints and publisher confirms must behave as they do in production.

## Conventions

- Unit tests are named `*Test` and integration tests `*IntegrationTest`; both run in `./mvnw verify`.
- Arrange, Act, Assert, separated by blank lines.
- Method names describe behaviour, for example `rejectsBodyOneByteOverLimit()` or `ignoresRepeatedBrokerMessage()`.
- One behaviour per test. Several assertions are fine when they describe that behaviour.
- Deterministic: inject `Clock` and ID generators; no `Thread.sleep`. Wait for asynchronous results with a bounded poll (Awaitility, pending approval).
- Independent: each test creates its own data; no order between tests; reuse containers per class.
- Mock only at boundaries you own (clients, ports). Never mock the class under test, JDBC or RabbitMQ in an integration test.
- Cover failure paths and boundaries: exactly at the limit and one over, duplicates, timeouts, nacks and returns, a crash between commit and acknowledgement, recovery after a lease expires.

```java
@Test
void rejectsBodyOneByteOverLimit() {
    byte[] body = new byte[MAX_BODY_BYTES + 1];

    var response = postWebhook(seedToken, body);

    assertThat(response.statusCode()).isEqualTo(413);
    assertThat(countRows("intake_event")).isZero();
}
```

## Commands

- Everything: `./mvnw verify`. Integration tests need Docker running.
- One module and what it depends on: `./mvnw -pl ingestion-service -am verify`
- One test class: `./mvnw -pl ingestion-service -am test -Dtest=IntakeControllerIntegrationTest -Dsurefire.failIfNoSpecifiedTests=false`

## Rules

- Never report a test as passing without running it. Quote the actual result: tests run, failures, errors, skipped.
- Never weaken an assertion, add `@Disabled`, or skip tests to make a build pass. Fix the cause, or report it.
- Start a bug fix with a failing test that reproduces the bug.
- A flaky test is a bug: fix it, or quarantine it only with an issue and the owner's approval.
