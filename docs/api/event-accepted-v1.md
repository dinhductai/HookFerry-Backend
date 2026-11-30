# Message `event.accepted`, schema version 1

Ingestion publishes one `event.accepted` message for every webhook it has accepted, through its outbox; Delivery consumes it, stores the event and creates its initial run (S7). Since S6.

The source of truth is in `contracts`, package `io.github.dinhductai.hookferry.contracts.event`: the record `EventAcceptedV1`, the JSON Schema `event-accepted-v1.schema.json` and the example `event-accepted-v1.example.json`, next to it. The names are in `io.github.dinhductai.hookferry.contracts.Messaging`.

## Routing

| | |
| --- | --- |
| Virtual host | `RABBITMQ_DEFAULT_VHOST`, `hookferry` locally |
| Exchange | `hookferry.events`: topic, durable, declared by Ingestion |
| Routing key | `event.accepted` |
| Queue | `delivery.events`, classic and durable, bound with `event.*`, declared by Delivery (S7). Until it exists, the broker returns every message and Ingestion keeps it pending |
| Dead letters | Refused messages go through the direct exchange `hookferry.dlx`, routing key `delivery.events`, to `delivery.events.dlq` ([ADR 0003](../adr/0003-classic-durable-queues-with-a-dead-letter-queue.md)) |

## AMQP properties and headers

| Property or header | Value |
| --- | --- |
| `message_id` | The Broker Message ID, equal to `messageId` in the body: one per outbox record, the same on every re-publish |
| `type` | `event.accepted` |
| `content_type` | `application/json`; the body is UTF-8 JSON |
| `delivery_mode` | `2`, persistent |
| `x-correlation-id` (header) | The webhook request's correlation ID: 1 to 64 letters, digits, `-` or `_`. Consumers restore it into their logging context |
| `traceparent` (header) | The W3C trace context captured with the request, version 00; only when there was a valid one |
| `spring_returned_message_correlation`, `spring_listener_return_correlation` (headers) | Set by Spring AMQP to match returns and confirms to the publish attempt: the first is a new ID for every attempt. Consumers ignore them |

No other property is set: `priority` is `0`, and `correlation_id`, `reply_to`, `expiration`, `timestamp`, `user_id` and `app_id` are absent.

## Body

```json
{
  "schemaVersion": 1,
  "messageId": "980ed8e7-598d-4322-9256-ccf42e150fb3",
  "messageType": "event.accepted",
  "occurredAt": "2026-11-28T14:03:12.481Z",
  "correlationId": "ab0001f8-a03e-4b14-aeb9-fee6a80bed79",
  "event": {
    "eventId": "59fb2b9a-3050-4382-a310-79aa3181d24e",
    "endpointId": "edc2df1c-cc35-4cef-a36d-48edc088de06",
    "receivedAt": "2026-11-28T14:03:12.402Z",
    "sourceIp": "203.0.113.7",
    "method": "POST",
    "queryString": "source=shop",
    "headers": [["Host", "localhost:8092"], ["User-Agent", "curl/8.11.0"], ["Content-Type", "application/json"], ["Content-Length", "12"]],
    "contentType": "application/json",
    "bodyBase64": "eyJvcmRlciI6NDJ9",
    "bodySize": 12,
    "bodySha256": "54985dc3c12fada7a1b1db53cf23d3cbd4bcbe64e1cef95071e2073e2ceff4ed"
  },
  "provider": null
}
```

| Field | Type | Meaning |
| --- | --- | --- |
| `schemaVersion` | integer | Always `1` |
| `messageId` | UUID | The Broker Message ID, as in `message_id` |
| `messageType` | string | Always `event.accepted` |
| `occurredAt` | date-time | When Ingestion accepted the event and created the outbox record |
| `correlationId` | string | As in `x-correlation-id` |
| `event.eventId` | UUID | The HookFerry Event ID from the 200 response |
| `event.endpointId` | UUID | The endpoint whose token was in the path |
| `event.receivedAt` | date-time | When Ingestion received the request |
| `event.sourceIp` | string or null | The TCP peer address; forwarded headers are not trusted |
| `event.method` | string | Always `POST` |
| `event.queryString` | string or null | The raw query string; for inspection only, never forwarded to a destination |
| `event.headers` | array of `[name, value]` | Every header line in the order Ingestion stored it, duplicates kept (grouped by name, see the README) |
| `event.contentType` | string or null | The `Content-Type` header |
| `event.bodyBase64` | string | The exact body bytes, standard base64 with padding; an empty body is `""` |
| `event.bodySize` | integer | The number of body bytes |
| `event.bodySha256` | string | SHA-256 over the body bytes, 64 lowercase hexadecimal characters |
| `provider` | object or null | `null` for Generic endpoints. From M2, GitHub's `{"type": "GITHUB", "deliveryId": "…", "eventType": "push"}` |

Timestamps are ISO-8601 in UTC with the precision they were stored with, up to microseconds. Every field is present in every message; the nullable ones are `null`, never missing.

**Size.** A message is at most about 11.2 MB: Ingestion accepts bodies of at most 8 MiB (11,184,812 bytes in base64) and request heads of at most 8 KB, under RabbitMQ's default `max_message_size` of 16 MiB.

## How Delivery reads it (S7)

- **Every rule above is checked** before anything is stored:
  - the AMQP properties `message_id`, `type`, `content_type` and `x-correlation-id`;
  - one JSON object, valid UTF-8, with no repeated key and nothing after it;
  - each field's presence, JSON type and format;
  - timestamps with an offset, years 1 to 9999 and at most microseconds;
  - `sourceIp` an IP literal;
  - canonical base64 matching `bodySize` and `bodySha256`;
  - no NUL character or unpaired surrogate in stored text;
  - the envelope's `messageId`, `messageType` and `correlationId` equal to the properties.
- **Unknown fields are ignored,** and no size limit is applied below what RabbitMQ carries.
- **A message that breaks a rule is refused without requeue,** so it is dead-lettered to `delivery.events.dlq`. Delivery logs the problem and the field, never a value.
- **Each event has exactly one `event.accepted` message.** A known `message_id` carrying the same event is a duplicate: acknowledged, nothing changes. A message conflicting with what is stored is dead-lettered: the event under another `message_id`, a known `message_id` with another event, or changed event data. Stored data is never overwritten.
- **`provider` is checked but not stored** until M2.

## Guarantees and compatibility

- **At least once.** A message can arrive more than once, always with the same `message_id` and the same content: the outbox publishes it again after a crash, a failed status update or a confirm timeout. Consumers deduplicate on `message_id` (S7).
- **No order** between messages is promised; a re-published message can arrive after later ones.
- **Within version 1, fields are only ever added**, and consumers ignore fields they do not know. A breaking change becomes schema version 2, consumed alongside version 1.
- The producer's test in Ingestion checks every message it builds, and the example, against the schema. That check is structural (types, constants, patterns, formats, required and undeclared fields), not a full JSON Schema validator (TD-30).
