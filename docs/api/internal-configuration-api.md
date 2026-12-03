# Internal configuration API, version 1

Management serves each endpoint's configuration to the two services that keep copies of it: Ingestion and Delivery (S4). Each gets its own view, holding only what it needs. Since S3.

## Access

- Run from the IDE: on Management's own port, `127.0.0.1:8091`.
- In containers (S13): only on Compose's `default` network, at `http://management-service:8080`. Management publishes no port and is not on the edge's network, so neither the edge nor the Shell or Operations can reach it. The edge answers `404` to `/internal/**` on both of its listeners.
- Every request sends `Authorization: Bearer <HOOKFERRY_INTERNAL_TOKEN>`. The scheme name may be in any case. Management compares the SHA-256 digests of the presented and configured tokens in constant time.
- A missing or wrong token gets `401` with `WWW-Authenticate: Bearer`.
- Only the four `GET` requests below are allowed. Any other path or method gets `401` without the token and `403` with it.
- No sessions: Management sets no cookie, and every request authenticates on its own.
- M1-4 replaces the shared token with OAuth2 client credentials and the scope `config.read`.

## Requests

| Request | Answer |
| --- | --- |
| `GET /internal/v1/ingestion/endpoints` | `200` with `{"endpoints": [ingestion view, …]}` |
| `GET /internal/v1/ingestion/endpoints/{endpointId}` | `200` with one ingestion view |
| `GET /internal/v1/delivery/endpoints` | `200` with `{"endpoints": [delivery view, …]}` |
| `GET /internal/v1/delivery/endpoints/{endpointId}` | `200` with one delivery view |

- Lists hold every endpoint, `DISABLED` and `DELETED` ones included: a deleted endpoint stays as a tombstone, so copies learn of the deletion. They are ordered by `endpointId` and not paged; a list is an object so that a page cursor can be added later.
- `configVersion` starts at 1 and rises by 1 with every change to an endpoint. A consumer applies a view only if its `configVersion` is higher than the one it holds.
- Responses are `application/json`. The examples use the development seed's IDs and made-up token values.

### Ingestion view

| Field | Type | Meaning |
| --- | --- | --- |
| `endpointId` | UUID | The endpoint |
| `configVersion` | integer | Version of this configuration |
| `status` | `ACTIVE`, `DISABLED` or `DELETED` | Only `ACTIVE` endpoints accept webhooks |
| `sourceType` | `GENERIC` | `GITHUB` arrives in M2 |
| `ingestTokenSha256` | string | The hash of the ingest token, never the token |

`ingestTokenSha256` is **SHA-256 over the token's UTF-8 bytes, as 64 lowercase hexadecimal characters**.

- To store it in `endpoint_replica.ingest_token_sha256 bytea`, decode the hexadecimal to its 32 bytes, for example with `HexFormat.of().parseHex(value)`.
- To match a webhook, compute SHA-256 over the UTF-8 bytes of the `{token}` in `/hooks/{token}` and look up those 32 bytes.
- **The token's shape is a contract (S13):** the edge routes a webhook only when the token is 43 to 64 characters from `A`–`Z`, `a`–`z`, `0`–`9`, `-` and `_` (URL-safe Base64 without padding), and answers `404` to any other. The development seed already refuses another shape; Management's token generator (M1-5) must produce this shape, for example 32 random bytes in URL-safe Base64 (43 characters).
- To check the development seed's value by hand, without the token in any argument: `sed -n 's/^HOOKFERRY_DEV_SEED_TOKEN=//p' deploy/.env | tr -d '\n' | sha256sum`.

```json
{
  "endpoints": [
    {
      "endpointId": "edc2df1c-cc35-4cef-a36d-48edc088de06",
      "configVersion": 1,
      "status": "ACTIVE",
      "sourceType": "GENERIC",
      "ingestTokenSha256": "50089b62e3e055198ea7a9b04b597203e56cc6a080b90aeb0a5a532922138910"
    }
  ]
}
```

### Delivery view

| Field | Type | Meaning |
| --- | --- | --- |
| `endpointId` | UUID | The endpoint |
| `projectId` | UUID | Its project |
| `name` | string, at most 100 characters | Its name |
| `configVersion` | integer | Version of this configuration |
| `status` | `ACTIVE`, `DISABLED` or `DELETED` | |
| `destinationUrl` | string | Where events are delivered. It may hold credentials, so never log it |

```json
{
  "endpointId": "edc2df1c-cc35-4cef-a36d-48edc088de06",
  "projectId": "421da14a-2bca-4fd7-b7d5-954265e1f82b",
  "name": "Development endpoint",
  "configVersion": 1,
  "status": "ACTIVE",
  "destinationUrl": "http://localhost:8099/hook"
}
```

## Errors

Errors are RFC 9457 Problem Details (`application/problem+json`) with `type`, `title`, `status`, `detail`, `instance` and `correlationId`; `correlationId` equals the response's `X-Correlation-ID` header.

| Status | `type` | When |
| --- | --- | --- |
| 400 | `urn:hookferry:problem:bad-request` | `endpointId` is not a UUID, or the path is malformed (for example it contains `;`) |
| 401 | `urn:hookferry:problem:unauthorized` | The token is missing or wrong |
| 403 | `urn:hookferry:problem:forbidden` | A valid token, but a path or method without a rule |
| 404 | `urn:hookferry:problem:endpoint-not-found` | No endpoint has this ID |
| 500 | `urn:hookferry:problem:internal-server-error` | Anything unexpected, for example the database is down |

```json
{
  "type": "urn:hookferry:problem:endpoint-not-found",
  "title": "Not Found",
  "status": 404,
  "detail": "No endpoint has this ID.",
  "instance": "/internal/v1/delivery/endpoints/0b9e5a1c-3d2f-4e6a-8b7c-9d0e1f2a3b4c",
  "correlationId": "5f0c3a8e-2b1d-4c6e-9a7f-8e1d2c3b4a59"
}
```

## Consumers

Since S4, Ingestion and Delivery call their list request at startup and then every `HOOKFERRY_CONFIG_RECONCILE_INTERVAL` (60 s), never on a request path. Each consumer:

- sends `X-Correlation-ID` with a new UUID per call, so both services' log lines for one call share it;
- reads only a `200` answer: any other status, a redirect or `206` included, fails the run without reading the body, and a redirect is never followed;
- reads the JSON with the types documented above and no conversion: `configVersion` must be a JSON integer (`8`, not `8.0`, `8.9` or `"8"`), every other field a JSON string, and a key must not repeat within an object;
- checks the whole list before applying any of it, and rejects the whole list if one endpoint has a missing field, a malformed UUID, a `configVersion` below 1, a `status` or `sourceType` it does not know, an `ingestTokenSha256` that is not 64 lowercase hexadecimal characters, or an `endpointId` (or, for Ingestion, a hash) that appears twice;
- applies, in one transaction, only views whose `configVersion` is higher than the one it holds, and never deletes a row.

## Compatibility

Within version 1, fields are only ever added, and consumers ignore fields they don't know. A breaking change becomes `/internal/v2`, served alongside version 1 until both consumers have moved.

A new `status` or `sourceType` value is not an added field: a consumer that does not know it rejects the whole list and keeps its last state. So a new value, such as `GITHUB` in M2, ships to Management and its consumers in the same release.

## Try it

With the local infrastructure and Management running, in Git Bash from the repository root:

```bash
internal_api() {
  sed -n 's/^HOOKFERRY_INTERNAL_TOKEN=/Authorization: Bearer /p' deploy/.env | curl -s -H @- "http://127.0.0.1:8091$1"
}
internal_api /internal/v1/ingestion/endpoints
internal_api /internal/v1/delivery/endpoints
curl -s -i http://127.0.0.1:8091/internal/v1/delivery/endpoints     # 401 without the token
```

Never put the token in a command's arguments, as in `curl -H "Authorization: Bearer $TOKEN"`: other programs on the machine, and on most systems other users, can read a running program's arguments (`ps`, Task Manager, `/proc/<pid>/cmdline`). `internal_api` lets `sed` turn the line in `deploy/.env` into the header and hands it to curl on standard input (`-H @-`), so the token is in no argument and no shell variable. Define it once per Git Bash session, from the repository root. Windows PowerShell 5.1 changes what it pipes to `curl.exe`, so use Git Bash for these calls.

The OpenAPI description (springdoc) is not generated yet; this page is the contract until it is.
