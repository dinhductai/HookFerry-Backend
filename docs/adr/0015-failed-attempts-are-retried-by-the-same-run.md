# 0015. Failed attempts are retried by the same run, on a schedule in the database

- **Status:** Proposed
- **Date:** 2026-12-22
- **Deciders:** project owner
- **Related:** M2-1 (proposal, Q1 and Q2 approved 2026-12-22), PRD FR-23 to FR-25, AC-7, AC-8 and D7, ADR 0004, TD-37, TD-38, TD-44

## Context

Until M2-1 a run made one attempt, so a destination that was down for a minute lost its webhooks until someone noticed. A retry must survive a restart of Delivery, must not be sent when it cannot help, and must end at some point.

## Decision

**The run waits in the database.** Recording a failed attempt either ends its run or queues it again with a later `next_attempt_at`, in the same transaction as the attempt's outcome. The dispatcher already claims runs by that time, so a retry needs no timer, delayed message or extra thread, and a restart loses none.

**What is retried:** 408, 429, every 5xx, timeouts, failed or lost connections, TLS handshakes that fail for a reason other than the certificate, and failures nothing classifies. Every other status, an invalid certificate and a blocked request end the run `FAILED` at once.

**Every DNS failure is retried.** FR-23 asks for temporary ones only, but Java reports a name that does not exist and a DNS server that does not answer with the same exception.

**The schedule (D7):** 7 attempts, after 10 s, 1 min, 5 min, 30 min, 2 h and 6 h, each wait varied by up to 10% either way. `Retry-After` on a 429 or 503 can lengthen a wait, up to the longest of the schedule; it never shortens one. After the last attempt the run ends `EXHAUSTED`, a status of its own: `FAILED` means that trying again would not help.

**Interrupted attempts do not count.** They say something about Delivery, not about the destination. A run interrupted 10 times ends `FAILED`, so one that stops Delivery every time cannot do so for ever.

## Alternatives considered

- **Delayed messages or a dead-letter queue with a TTL in RabbitMQ:** a second place that holds the state of a run, which cancelling and showing the next attempt would have to reach.
- **A new run per retry:** the run ID would no longer group the attempts of one delivery, which is what FR-21 uses it for.
- **Telling DNS errors apart by the exception's message:** the text depends on the platform and its C library.

## Consequences

- **Positive:** an outage of up to about 8.6 hours costs no webhook and no work by hand.
- **Negative:** destinations see more repeats, for example when they did the work but answered too late. Delivery stays at least once, and the event ID stays the same.
- **Negative:** a mistyped host name ends `EXHAUSTED` after hours instead of `FAILED` at once.
- **Risks and follow-ups:** retries to a destination that times out can hold all four workers and delay other endpoints, until M2-2 limits the attempts at once per endpoint. The schedule is one setting for the installation until M2-2 makes it the endpoint's.
