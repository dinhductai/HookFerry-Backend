---
name: clean-code
description: "Pragmatic clean-code rules for HookFerry: naming, cohesion, SOLID, DRY, KISS, YAGNI, separation of concerns and useful comments. Use when writing new code, refactoring, or judging whether code is readable and maintainable."
---

# Clean code

The goal is code that a reviewer understands on first read. Apply principles pragmatically: the simplest design that meets the task and respects the architecture wins.

## Principles in practice

- **Single responsibility:** one reason to change per class. `OutboxRelay` publishes; it does not build HTTP responses.
- **Interfaces:** introduce one only when two implementations or a needed test seam exist now, not "for later" (YAGNI).
- **DRY:** remove duplicated *knowledge* (rules, constants, SQL fragments). Tolerate small similar code when merging it would couple unrelated features or services.
- **KISS:** plain classes and functions before patterns. No factories, strategies or generic "managers" without a concrete need.
- **Separation of concerns:** transport (controllers, listeners, components), application logic, persistence and integration live apart.
- **Explicit dependencies:** constructor or function parameters; no hidden globals or mutable static state.
- **Composition over inheritance.**

## Naming

- Names state intent in domain terms: `acceptWebhook`, `claimDueRuns`, `DeliveryAttempt`, not `process`, `handle2`, `Helper` or `data`.
- Booleans read as questions: `isRoutable`, `hasExpiredLease`.
- Keep the five identifiers distinct: `eventId`, `messageId`, `providerDeliveryId`, `runId`, `attemptId`.
- Make units explicit: prefer `Duration` or `DataSize` types, otherwise suffixes such as `timeoutMillis` or `maxBodyBytes`.

## Functions and classes

- A function does one thing at one level of abstraction. Extract a block when it needs a comment to explain *what* it does.
- Prefer early returns to deep nesting.
- Keep classes cohesive; split one when groups of methods use disjoint fields.
- Make illegal states unrepresentable with records, enums, discriminated unions and validated constructors.

## Constants and magic values

- Name meaningful literals (`MAX_BODY_BYTES`), or move them to configuration when they vary by environment.
- Obvious literals in context (`0`, `1`, `""`) are fine.

## Comments

Write comments for intent, constraints, trade-offs and non-obvious behaviour:

```java
// Acknowledge only after commit: if the process dies here, RabbitMQ redelivers,
// and the processed_message key turns the redelivery into a no-op.
```

Don't repeat the code:

```java
// increment the attempt count   <- delete this comment
attemptCount++;
```

Delete commented-out code and stale TODOs; record follow-ups in the task report instead.

## Smells to fix before review

- Dead code, unused parameters, speculative abstractions.
- Long parameter lists (introduce a record or type).
- Catch-all handlers that swallow errors.
- Optimisation without a measurement.

## Checklist

- [ ] Each class's responsibility fits in one sentence.
- [ ] Names use the domain language: Event, Delivery Run, Attempt, Broker Message ID.
- [ ] No rule or constant is duplicated across modules.
- [ ] Comments explain why, not what.
- [ ] Nothing was added "for later".
