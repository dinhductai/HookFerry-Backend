# 0003. Use classic durable queues with a dead-letter queue, not quorum queues

- **Status:** Accepted on 2026-11-30, with the owner's review of S7 (PR #10). It records decision P3 of the implementation plan, which the owner approved on 2026-11-28 and confirmed for S7 on 2026-11-30, with the findings S7 was asked to check in RabbitMQ's documentation.
- **Date:** 2026-11-30
- **Deciders:** project owner
- **Related:** P3 and S7 (implementation plan), architecture decisions A2 and B1, ADR template 0000

## Context

Delivery consumes `event.accepted` from one queue, `delivery.events`, on a single RabbitMQ 4.4.1 node. The consumer acknowledges a message only after the transaction that stores it has committed, refuses a message that can never be processed, and returns a message to the queue while storage is unavailable, for as long as that lasts (S7). RabbitMQ offers two durable queue types for this: classic queues and quorum queues.

RabbitMQ's documentation, read for the 4.4 series on 2026-11-30:

- **Quorum queues have a delivery limit, 20 by default since 4.0.** A message redelivered more times than the limit is dropped, or dead-lettered if a dead-letter exchange is set ([quorum queues](https://www.rabbitmq.com/docs/quorum-queues)). Setting `x-delivery-limit=-1` removes the limit, and the documentation does not recommend that.
- **What counts towards it changed in 4.3.** The limit now counts `delivery-count`:
  - `basic.reject` increments it, and so do a client crash and a lost connection;
  - `basic.nack` with `requeue=true` does not. Before 4.3 it did.
- **`basic.reject` and `basic.nack`** both requeue or dead-letter a single message ([negative acknowledgements](https://www.rabbitmq.com/docs/nack)). Only `basic.nack` can settle several at once (`multiple`). The documentation describes `basic.reject` as a failed processing and `basic.nack` as a message not processed. A requeued message returns to its original position in the queue when possible.
- **Dead-lettering** follows a `basic.reject` or `basic.nack` with `requeue=false`, an expired TTL, a length limit, or a quorum queue's delivery limit ([dead lettering](https://www.rabbitmq.com/docs/dlx)).
  - RabbitMQ adds an `x-death` header.
  - With `x-dead-letter-routing-key`, the routing key is replaced; without it, the message keeps its own.
- **Dead-lettering is not guaranteed by default.** Messages are re-published to the dead-letter target internally without publisher confirms, and removed from the original queue right after. They can be lost if the target queue is not available, and are silently dropped if the dead-letter exchange is missing. Only quorum queues offer at-least-once dead-lettering, and only with `dead-letter-strategy` set to `at-least-once` and `overflow` set to `reject-publish`. Even then, duplicates can appear in the target queue.

## Decision

`delivery.events` and `delivery.events.dlq` are classic durable queues, declared by Delivery with `x-queue-type: classic`, so a virtual host whose default queue type differs changes nothing. `delivery.events` dead-letters through the direct exchange `hookferry.dlx` with the routing key `delivery.events`.

The consumer settles each message on its own, `multiple=false`:

- `basic.ack` after the commit;
- `basic.nack` with `requeue=false` for a message that can never be processed: one the reader finds invalid, or one that conflicts with what is stored. A database error never dead-letters a message, whatever its SQL state: a constraint or type error after the reader's checks points at the database, which can be fixed;
- `basic.nack` with `requeue=true` after a pause of 1 s, doubling to 30 s, while storage fails.

If a settlement fails, its outcome is unknown and the channel may still hold the message. The consumer never settles again: it aborts the channel, so RabbitMQ returns every unacknowledged message on it to the queue, and resets the connection if the channel ever stayed open. Redelivered messages are recognised as duplicates.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Classic durable queue with a dead-letter queue | Simple on one node; no limit cuts off a valid message that waits through a long database outage; the consumer decides itself what is dead-lettered | Dead-lettering is at-most-once; no broker-side limit stops a message that fails forever for an unexpected reason | Chosen |
| Quorum queue with the default delivery limit of 20 | Replicated across nodes; poison messages are stopped by the broker; at-least-once dead-lettering is possible | Needs a cluster to replicate; lost connections count towards the limit, so a valid message could be dead-lettered after 20 broken connections during an outage; more memory and disk per queue | One node gains nothing from replication, and a delivery limit could dead-letter valid messages during long outages |
| Quorum queue with `x-delivery-limit=-1` | Replicated; no valid message is cut off | Gives up the protection the delivery limit is for; not recommended by RabbitMQ | Same cost as quorum, none of the benefit on one node |

## Consequences

- **Positive:** a valid message is never dead-lettered because PostgreSQL was down, however long that lasts. The consumer, not a broker counter, decides what goes to the dead-letter queue, and every such decision is logged with its reason.
- **Trade-offs accepted:**
  - Dead-lettering is at-most-once: a refused message could be lost if `delivery.events.dlq` were missing. Delivery declares it together with `delivery.events`, so this needs the queue to be deleted by hand (TD-33).
  - A message that fails storage for a reason the consumer cannot classify, such as a bug, is retried for ever, paced by the backoff (TD-35).
- **Risks and follow-ups:**
  - Moving to quorum queues, for example for a cluster, must set the delivery limit deliberately: lost connections count towards it.
  - The settlements chosen here are already the right ones for quorum queues: `basic.nack` with requeue does not count from 4.3 on, and refusals use `requeue=false`.
  - At-least-once dead-lettering would also need `dead-letter-strategy=at-least-once` and `overflow=reject-publish`.

## Verification

S7's integration tests, against the pinned RabbitMQ 4.4.1 image:

- **Topology:** the declared queues are durable and classic, with these dead-letter arguments.
- **Dead-lettering:** a refused message reaches `delivery.events.dlq` with its `x-death` header.
- **Storage failures:** they are retried twelve times and more without dead-lettering, and a PostgreSQL outage ends with the message stored.
- **Broker restarts:** messages survive them.
- **Existing queues:** a `delivery.events` with other arguments is never consumed from or changed.
