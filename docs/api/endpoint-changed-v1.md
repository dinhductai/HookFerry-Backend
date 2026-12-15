# Message `endpoint.changed`, schema version 1

Management publishes one `endpoint.changed` message for every change to an endpoint, through its outbox (M1-5). Ingestion and Delivery consume it: they fetch the endpoint's view from the [internal API](internal-configuration-api.md) and apply it if its version is newer than theirs.

The message is a **hint, never the data**: it holds no setting, token, hash or destination, only which endpoint changed and to which version. Losing one only delays a change until the consumer's next reconciliation, every 60 seconds; a repeated, late or reordered one changes nothing, because a consumer applies only a newer version.

The source of truth is in `contracts`, package `io.github.dinhductai.hookferry.contracts.config`: the record `EndpointChangedV1`, the JSON Schema `endpoint-changed-v1.schema.json` and the example `endpoint-changed-v1.example.json`. The names are in `io.github.dinhductai.hookferry.contracts.Messaging`.

## Routing

| | |
| --- | --- |
| Virtual host | `RABBITMQ_DEFAULT_VHOST`, `hookferry` locally |
| Exchange | `hookferry.config`: topic, durable, declared by Management, Ingestion and Delivery with the same properties |
| Routing key | `endpoint.changed` |
| Queues | `ingestion.config` and `delivery.config`, classic and durable, each bound with `endpoint.*` and declared by its consumer. Until one is bound, the broker returns every message and Management keeps it |

## Consuming

Ingestion consumes `ingestion.config` and Delivery `delivery.config`, each with one consumer, a prefetch of 1 and manual acknowledgement. For each message the consumer:

- reads only `schemaVersion` (it must be `1`) and `endpointId`; a message it cannot read is refused without requeue and dropped, since the queues have no dead-letter queue and the next reconciliation applies the change anyway;
- fetches `GET /internal/v1/<service>/endpoints/{endpointId}` and checks the view as it checks a list;
- applies it in one transaction if its `configVersion` is higher than the stored one and its `configurationEpoch` is the one the replica holds. A view from another epoch starts a full reconciliation at once instead; a `404` is acknowledged and left to the reconciliation;
- on a failure that may pass (Keycloak, Management or PostgreSQL unavailable, a timeout), waits `hookferry.config-replica.notification-retry-delay` (5 s) and requeues the message, for as long as it takes. An invalid view is acknowledged: fetching it again would give the same answer.

No Broker Message ID is recorded: applying a version twice changes nothing. Delivery also settles the endpoint's queued runs in the same transaction ([query API](delivery-query-api.md), `CANCELLED`).

## AMQP properties and headers

| Property or header | Value |
| --- | --- |
| `message_id` | The Broker Message ID, equal to `messageId` in the body: one per outbox row, the same on every re-publish |
| `type` | `endpoint.changed` |
| `content_type` | `application/json`; the body is UTF-8 JSON |
| `delivery_mode` | `2`, persistent |
| `x-correlation-id` (header) | The correlation ID of the admin request that made the change |

## Body

| Field | Type | Meaning |
| --- | --- | --- |
| `schemaVersion` | integer | Always `1` |
| `messageId` | UUID | The Broker Message ID |
| `messageType` | string | Always `endpoint.changed` |
| `occurredAt` | date-time | When Management committed the change |
| `correlationId` | string | As the header |
| `endpointId` | UUID | The endpoint that changed |
| `configVersion` | integer, at least 1 | Its version after the change |

```json
{
  "schemaVersion": 1,
  "messageId": "6f0e2a4c-8b1d-4c3e-9f5a-7d2b0c1e3a48",
  "messageType": "endpoint.changed",
  "occurredAt": "2026-12-14T10:15:30.123456Z",
  "correlationId": "c0ffee00-1234-4abc-8def-0123456789ab",
  "endpointId": "5a2c9e71-4b3d-4f8e-a6c1-0d9e8f7a6b51",
  "configVersion": 3
}
```

## Publishing

- The outbox row is written in the transaction that changes the endpoint, so a committed change always gets its message, at least once. A refused change writes none.
- The relay publishes with the mandatory flag and publisher confirms, and removes a row only after a positive confirm for a routed message. A failure keeps the row, with its reason, and retries it after 1 s, doubling to at most 60 s.
- The development seed writes no row: it runs at startup, and the consumers reconcile.

## Compatibility

Within version 1, fields are only ever added, and consumers ignore fields they don't know. A breaking change becomes version 2, consumed alongside version 1.
