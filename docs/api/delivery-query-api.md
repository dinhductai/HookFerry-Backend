# Delivery query API, version 1

Delivery shows the webhooks it stored, with every delivery run and attempt, to the Operations app. Read only. Since S9.

The OpenAPI 3.1 document at `/v3/api-docs` (JSON) and `/v3/api-docs.yaml` (YAML) is generated from the code and describes the same operations, fields and errors. Those are the only two documentation routes: there is no Swagger UI.

## Access

- Run from the IDE: on Delivery's own port, `127.0.0.1:8093`, with a token from a running Keycloak.
- In containers (S13): only through the edge's dashboard listener, `127.0.0.1:8080` by default. The edge routes `/api/` to the BFF, which relays exactly `GET` and `HEAD` for `/api/delivery/events` and `/api/delivery/events/{eventId}` (one path segment), and `POST` for `/api/delivery/events/{eventId}/reveal` (M1-7). The answers are streamed, and the edge refuses any `Host` but `localhost` and `127.0.0.1`. Delivery publishes no port.
- **A Keycloak access token is required** (M1-4, [ADR 0010](../adr/0010-service-accounts-for-the-internal-api.md)): `Authorization: Bearer <token>`, never in a query or form parameter. Delivery checks it as an OAuth2 resource server: the signature against the realm's keys (fetched from `HOOKFERRY_JWK_SET_URI`, cached), the issuer `HOOKFERRY_ISSUER_URI` (the public one), the audience `hookferry-delivery`, and the expiry and not-before times with 30 seconds of skew. Then the realm role `hookferry-admin` from `realm_access.roles` is required; a scope grants nothing. The OpenAPI documents need the same.
  - In practice the token is the operator's, which the BFF relays from the session (and refreshes) on every request it passes on. A service account's token names Management, never Delivery, and is refused.
  - Only `GET /actuator/health` and its groups are open, and the RFC 9728 metadata at `/.well-known/oauth-protected-resource`, which Spring Security 7 serves to anyone (Delivery's own address and `bearer_methods_supported` only). Every other path is refused: `401` without a valid token, `403` with one. Within `/api/delivery/**` a caller with the role gets Spring MVC's own `404` and `405`; anyone else gets the refusal only.
- Through the edge, only the BFF reaches these routes (M1-1, [ADR 0007](../adr/0007-the-bff-relays-the-dashboard-api-to-delivery.md)). `/v3/api-docs`, `/v3/api-docs.yaml` and every other Delivery path get the edge's or the BFF's `404`. Delivery is on Compose's `default` network only, where Management, Ingestion and the BFF can still reach it directly, but none of them holds an operator's token but the BFF (TD-46, partly resolved).
- Through the edge, a method other than `GET`, `HEAD`, `POST`, `PATCH` and `DELETE` gets the edge's `405` Problem Details before reaching the BFF, and the BFF answers `405` to any method its routes above do not take, and every answer also carries the dashboard's security headers (`Content-Security-Policy` and others). Delivery's own answers, errors included, pass through unchanged. If Delivery is down, the edge answers `502` with the type `urn:hookferry:problem:upstream-unavailable`.
- No CORS: a browser on another origin cannot read the answers.
- Every answer, errors included, carries `Cache-Control: no-store` and an `X-Correlation-ID`. Requests that Tomcat refuses while parsing them, such as a path with an encoded slash or NUL or an unencoded `{`, get Tomcat's own HTML `400` without either.
- No log line quotes a request's path or query. Spring MVC's `PageNotFound` logger (`No mapping for GET <path>`) runs at `error` and Tomcat's `Http11Processor` (which quotes a request target it refuses) at `warn`, as in Ingestion; their other lines at lower levels are lost with them.

## Requests

| Request | Answer |
| --- | --- |
| `GET /api/delivery/events?limit=50&before=<cursor>` | `200` with `{"events": [event summary, …], "nextCursor": …}`, newest first |
| `GET /api/delivery/events/{eventId}` | `200` with one event detail |
| `POST /api/delivery/events/{eventId}/reveal` | `200` with the event's masked values, unmasked (M1-7) |

- `limit` is a whole number from 1 to 200, 50 when absent. An empty, repeated, signed or zero-padded value is a `400`.
- `eventId` is a UUID in its 8-4-4-4-12 form, in either case.
- Events are ordered by received time, newest first, the event ID breaking a tie (PostgreSQL's order: the bytes of the UUID). There is no total count, which would scan the table.
- `nextCursor` is the `before` of the next, older page, or `null` when no older event is stored (M1-12). It is opaque: send it back unchanged. Events that arrive while you page appear only on the first page, so no event is repeated or skipped. Anything the API did not return, or a repeated or empty `before`, is a `400`.
- Timestamps are ISO-8601 in UTC, such as `2026-11-30T10:00:00.123456Z`.
- A field that is unknown or does not apply is `null`, never left out. An empty value stays empty: `null` and `""`, or `null` and an empty list, mean different things.

### Event summary

| Field | Type | Meaning |
| --- | --- | --- |
| `eventId`, `endpointId` | UUID | |
| `endpointName` | string or `null` | From Delivery's replica of the endpoint; `null` while the replica does not know it |
| `receivedAt` | timestamp | When Ingestion received the webhook |
| `contentType` | string or `null` | The stored `Content-Type`, `null` if the webhook had none |
| `bodySize` | integer | Bytes |
| `latestRun` | object or `null` | The run created last, the run ID breaking a tie |
| `latestRun.runId`, `.kind`, `.status`, `.attemptCount` | | `kind` is `INITIAL` until M2; `status` is `QUEUED`, `IN_PROGRESS`, `SUCCEEDED`, `FAILED`, `EXHAUSTED` (M2-1: every allowed attempt failed) or `CANCELLED` (M1-5) |
| `latestRun.nextAttemptAt` | timestamp or `null` | When a `QUEUED` run is due for its first attempt or its next retry; `null` for any other status (M2-1) |
| `latestRun.cancelReason` | string or `null` | Only for a `CANCELLED` run: `ENDPOINT_DISABLED`, `ENDPOINT_DELETED`, `DESTINATION_CHANGED` or `ENDPOINT_UNKNOWN` (M2-1) |
| `latestRun.lastAttempt` | object or `null` | The attempt with the highest number, finished or not; `null` before the first |
| `lastAttempt.attemptNumber`, `.startedAt` | | |
| `lastAttempt.finishedAt`, `.outcome`, `.statusCode`, `.durationMillis` | or `null` | `null` while the attempt is in flight; `statusCode` is also `null` when no response arrived, and `durationMillis` when the attempt was interrupted (M1-12) |

The list never holds headers, query strings, bodies, responses or destinations.

### Event detail

| Field | Type | Meaning |
| --- | --- | --- |
| `eventId`, `endpointId`, `endpointName`, `receivedAt`, `contentType` | | As in the summary |
| `correlationId` | string | The ID Ingestion gave the webhook, to find its log lines |
| `sourceIp` | string or `null` | The address Ingestion saw it come from |
| `headers` | `[{"name", "value"}, …]` | Every line in the order received, duplicates kept, sensitive values masked |
| `queryString` | string or `null` | Masked; `null` when the request had none, `""` when it was empty, `***` when it could not be classified |
| `body` | encoded bytes | Exactly what was received. **Not masked.** |
| `bodySha256` | string | 64 lowercase hexadecimal characters |
| `runs` | list | Newest first, the run ID breaking a tie |
| `runs[].runId`, `.kind`, `.status`, `.attemptCount`, `.createdAt` | | |
| `runs[].cancelReason`, `.nextAttemptAt` | or `null` | As in the summary |
| `runs[].finishedAt` | timestamp or `null` | `null` while the run is queued or in progress; a cancelled run is finished when it is cancelled |
| `runs[].attempts` | list | By attempt number |
| `attempts[].attemptNumber`, `.startedAt` | | |
| `attempts[].finishedAt`, `.outcome`, `.statusCode`, `.durationMillis` | or `null` | Nothing is filled in for an attempt in flight; an interrupted one has no duration |
| `attempts[].errorDetail` | string or `null` | A fixed code such as `RESPONSE_TIMEOUT` or `LEASE_EXPIRED` |
| `attempts[].responseHeaders` | list or `null` | Masked as request headers are; `null` when no response arrived |
| `attempts[].responseExcerpt` | encoded bytes or `null` | The first 16 KiB of the response body, **not masked**; `null` when no response arrived, empty for an empty body |

A run's destination never appears: it may hold credentials. The stored data never changes: masking and encoding apply to the answer only.

### Encoded bytes

`{"encoding": "utf-8" or "base64", "data": "…", "size": n}`

- The bytes decide, never the `Content-Type`: bytes that decode strictly as UTF-8 (no malformed, truncated or overlong sequence, no encoded surrogate) and hold no NUL are returned as text; anything else in standard base64 with padding (RFC 4648).
- `size` is the number of stored bytes. Decoding `data` with its `encoding` gives back exactly the stored bytes.

## Masking

A masked value becomes `***`. An empty value stays empty.

**Headers**, request and response alike, names compared without case:

- `Authorization` and `Proxy-Authorization`: `Basic`, `Bearer`, `Digest` and `Negotiate` keep their scheme (`Bearer ***`), and nothing that follows it; any other value is masked whole.
- `Cookie`, `Set-Cookie`, `Cookie2`, `Set-Cookie2`.
- `Location`, `Content-Location`, `Referer`, `Link`, `Refresh`: a URL can carry credentials in its user information, path or query.
- A name that contains `token`, `secret`, `password`, `signature`, `apikey`, `session` or `auth`, once compared in lower case without `-`, `_` and `.`, so `X-API-Key`, `api_key` and `x.auth.token` all match.

**Query string**, split at `&` and `;`. Each name is percent-decoded strictly, as UTF-8 with `+` as a space, to classify it, and decoded again while it still holds `%`, up to three levels in all, since a server or a later hop may decode it more than once. The answer keeps every name, separator, repeat and empty parameter as received. A value is masked when:

- its name, at any of those levels, contains one of the keywords above, or it or a part of it between `?`, `#`, `&`, `;` and `=` is exactly `key`, `sig` or `code`, so `%2574oken` and `a%26key` are both caught;
- the value, decoded up to three times, holds such a `name=` (as a redirect URL can) or a URL with user information: the whole value is masked, never a decoded part;
- a deeper level of it cannot be decoded.

The whole query string becomes `***` when a name or value has a malformed percent-escape or bytes that are no UTF-8, and when a name is malformed at a deeper level or still holds `%` after three levels (`%25FF`, `%25252574oken`, `100%2525`): it fails closed and never falls back to the raw text.

**Listed by the administrator** (M1-7): the header names in `HOOKFERRY_MASKED_HEADERS`, comma-separated and compared without case, are masked in requests and responses too. Delivery refuses to start with an entry that is not a header name.

**Limits of masking.** It is a heuristic by name. It cannot find every secret in arbitrary webhook content: a secret under an innocent header or parameter name, a URL in another header, or a secret in a format other than `name=value` stays visible. Header values are not decoded at all. Bodies and response excerpts are never masked and may hold anything the sender or destination put there.

## Reveal (M1-7)

`POST /api/delivery/events/{eventId}/reveal`, with no body, answers what the detail masks, exactly as stored (FR-50):

| Field | Type | Meaning |
| --- | --- | --- |
| `eventId` | UUID | |
| `headers` | `[{"name", "value"}, …]` | Every request header line in the order received, unmasked |
| `queryString` | string or `null` | As received; `null` when the request had none |
| `attempts` | list | One entry, `{"runId", "attemptNumber", "responseHeaders"}`, for each attempt that received a response, by run and then by number; its header lines unmasked |

- It is a POST so that nothing prefetches, caches or bookmarks it, and so that the BFF checks the CSRF token before relaying it. It changes nothing.
- The same rule as the detail: the operator's token with the role `hookferry-admin`. It answers `400 invalid-event-id` and `404 event-not-found` like the detail, and `405` to any other method.
- Each reveal logs one line, `Masked values revealed`, with the `eventId`, the operator's subject (`operator`) and the correlation ID, never a value. A stored audit history comes with M3.
- Bodies and response excerpts are never masked, so they are not part of the answer.

## Errors

RFC 9457 Problem Details, `application/problem+json`, with `type`, `title`, `status`, `detail` (a fixed sentence, never a value sent), `instance` (`/api/delivery/events` for a request routed to the query API, `/` otherwise) and `correlationId`.

| Status | `type` | When |
| --- | --- | --- |
| 401 | `urn:hookferry:problem:unauthenticated` | No token, or one that fails a check; with `WWW-Authenticate: Bearer` and no reason (the reason's type is logged at DEBUG, never the token) |
| 403 | `urn:hookferry:problem:forbidden` | A valid token without the role `hookferry-admin`, or any token on a path outside the API |
| 503 | `urn:hookferry:problem:token-keys-unavailable` | Keycloak's keys could not be fetched to check the token; logged as a warning. Retry later |
| 400 | `urn:hookferry:problem:invalid-limit` | `limit` is malformed, empty, repeated or out of range |
| 400 | `urn:hookferry:problem:invalid-cursor` | `before` is not a `nextCursor` this API returned, or was sent empty or more than once |
| 400 | `urn:hookferry:problem:invalid-event-id` | The event ID is not a UUID in its 8-4-4-4-12 form |
| 404 | `urn:hookferry:problem:event-not-found` | No event with this ID is stored |
| 404, 405, 406 | `urn:hookferry:problem:not-found`, `method-not-allowed`, `not-acceptable` | Another path under `/api/delivery/`, method or media type, for a caller with the role |
| 503 | `urn:hookferry:problem:storage-unavailable` | Delivery's database cannot be reached or a statement times out |
| 500 | `urn:hookferry:problem:internal-server-error` | Anything else, logged once without messages |

## Consistency and load

- The list is one SQL statement. The detail is three (event, runs, attempts) in one read-only `REPEATABLE READ` transaction, so they show one snapshot even while the dispatcher records an attempt. An unknown event takes one statement. Nothing locks a row or calls another service. Masking, encoding and writing the answer happen after the transaction has ended.
- V4 adds the indexes the reads use: `event (received_at desc, event_id desc)` and `delivery_run (event_id, created_at desc, run_id desc)`.
- **A detail answer holds the whole body** (TD-43). Enforced limits, as of S9:
  - Ingestion accepts at most `HOOKFERRY_INGESTION_MAX_BODY_BYTES`, 1 MiB by default, which cannot be set above 8 MiB since the S6 review (`bb32c37`). Before it, from S5 (`9853ab2`), the setting allowed up to about 2 GiB.
  - RabbitMQ refuses a message over its `max_message_size`, 16 MiB in the pinned 4.4.1 image, as a test against the real broker checks. Delivery itself enforces no body limit.
  - Calculated, not enforced: a body travels in base64 inside the 16 MiB message, so Delivery cannot have stored one larger than about 12 MiB (16 MiB × 3/4 = 12,582,912 bytes, less the envelope). In base64 an answer then carries up to about 16 MiB for the body alone, held in memory while it is written.
- **A detail answer holds every attempt** (TD-44): each with up to 16 KiB of excerpt (about 21.3 KiB in base64) and its response headers. S9 makes one attempt per run, but lease recovery has no cap (TD-37), so the history has no bound.
