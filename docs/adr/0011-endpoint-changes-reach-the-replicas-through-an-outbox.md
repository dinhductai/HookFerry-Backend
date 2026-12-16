# 0011. Endpoint changes reach the replicas through an outbox hint, checked against a configuration epoch

- **Status:** Proposed
- **Date:** 2026-12-15
- **Deciders:** project owner
- **Related:** M1-5 (approved design, 14 Dec 2026); [ADR 0007](0007-the-bff-relays-the-dashboard-api-to-delivery.md), whose relay the admin API reuses; [ADR 0010](0010-service-accounts-for-the-internal-api.md); TD-13, TD-15, TD-18, TD-72

## Context

From M1-5 the operator changes endpoints through Management's admin API. Ingestion and Delivery keep their own copies (replicas) of the endpoints, read from Management's internal API every 60 seconds, so a change — a disabled endpoint, a rotated token — took up to a minute to apply. The webhook path must never wait on Management, so the copies stay. Two more gaps: the replicas trust `config_version` only ever rising, which a reset or restored Management database breaks (TD-18), and the admin API needs a BFF route, a version check against lost updates, and a published contract (TD-13).

## Decision

Every change writes, in the same transaction, a row to Management's `change_outbox`; a relay publishes it as `endpoint.changed` to the topic exchange `hookferry.config`, and each consumer then fetches that endpoint's view from the internal API. The message is a hint: it holds only the endpoint and its new version, never a setting or secret.

- Publishing follows Ingestion's outbox rules: mandatory flag, publisher confirms, a row removed only after a positive confirm for a routed message, retries with a backoff from 1 s to 60 s, no transaction held while waiting for the broker.
- The 60-second reconciliation stays, as the safety net for a lost message or a down broker.
- A random **configuration epoch**, created with Management's database, travels with every internal answer. A consumer that sees another epoch replaces its whole copy instead of comparing versions. Every endpoint the new epoch does not list becomes a tombstone with `config_version` 0, since its version counted in the old epoch: an endpoint listed again later in the new epoch wins at any version. The pin bump's stack check M8 found this: Management serves its internal API before its development seed runs, so a replica could tombstone the seed endpoint and then ignore it at version 1.
- The admin API is under `/api/management` on Management and at the same paths on the BFF, which relays a fixed list of routes with the shared relay. Each change sends the version it read in `If-Match` (`428` without, `412` when stale).
- springdoc publishes the admin API's OpenAPI document; the internal API keeps its Markdown contract.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Keep polling only, more often | No broker in Management | Load grows with the interval; still a delay | The operator expects a change to apply at once |
| Put the settings in the message | No second call | Tokens' hashes and destinations would travel through the broker and sit in queues; ordering matters | A hint plus a fetch keeps secrets off the broker, and is idempotent |
| Publish straight after commit, no outbox | Simpler | A crash between commit and publish loses the change until the next reconciliation | The outbox is already the project's pattern |
| Detect a reset database by versions going down | No new field | Cannot tell a reset from a stale read | The epoch is explicit and cheap |
| A generic BFF proxy for `/api/management/**` | Less code | Any path or method would reach Management | A fixed list is the rule set by ADR 0007 |

## Consequences

- **Positive:** a change applies within about a second when RabbitMQ is up, and within a minute otherwise; a reset Management database no longer leaves stale endpoints active (TD-18); tokens never move between endpoints, since rotation creates a new random one (TD-15); the admin API has an OpenAPI document (TD-13).
- **Trade-offs accepted:** Management now depends on RabbitMQ for fast changes, though not for its health or its APIs; each change costs one extra internal call per consumer.
- **Risks and follow-ups:** the consumers, and Delivery's cancellation of runs for disabled and deleted endpoints, arrive in M1-5's second pull request. A deleted endpoint's stored events are kept (TD-72).

## Verification

Integration tests in Management (outbox row per change, none for a refused one; the relay against a real RabbitMQ, returned until a queue is bound, then published and removed; the epoch in every internal answer), in the BFF (each route, headers passed and kept back, 404/405/413/401/403, CSRF), and the stack check group M in the pin bump.
