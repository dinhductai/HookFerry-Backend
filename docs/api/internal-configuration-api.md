# Internal configuration API, version 1

Management serves each endpoint's configuration to the two services that keep copies of it: Ingestion and Delivery (S4). Each gets its own view, holding only what it needs. Since S3.

## Access

- Run from the IDE: on Management's own port, `127.0.0.1:8091`.
- In containers (S13): only on Compose's `default` network, at `http://management-service:8080`. Management publishes no port and is not on the edge's network, so neither the edge nor the Shell or Operations can reach it. The edge answers `404` to `/internal/**` on both of its listeners.
- **Every request sends `Authorization: Bearer <access token>`** (M1-4, [ADR 0010](../adr/0010-service-accounts-for-the-internal-api.md)): a Keycloak access token of a service account, `hookferry-ingestion` or `hookferry-delivery`, from the client-credentials grant. Management accepts a token only if:
  - it is signed by a key of the realm's key set, fetched from `HOOKFERRY_JWK_SET_URI` and cached;
  - its `iss` is `HOOKFERRY_ISSUER_URI`, the public issuer `http://hookferry.localhost:8080/auth/realms/hookferry`, wherever the token was asked for;
  - its `aud` contains `hookferry-management`;
  - it has not expired and is already valid, with 30 s of clock skew;
  - its `scope` contains `config.read`, which only the two service accounts get.
- No token, or one that fails any check but the scope, gets `401 unauthenticated` with `WWW-Authenticate: Bearer`; the answer never says which check failed. A valid token without the scope gets `403 forbidden`.
- Only the four `GET` requests below are allowed. Any other path or method gets `401` without a token and `403` with one.
- No sessions: Management sets no cookie, and every request authenticates on its own.
- Both accounts have the same scope, so either can read both views; separate accounts let the owner tell the two services apart and change one secret without the other.
- Before M1-4 a shared token, `HOOKFERRY_INTERNAL_TOKEN`, stood in for this; it is no longer read.

## Requests

| Request | Answer |
| --- | --- |
| `GET /internal/v1/ingestion/endpoints` | `200` with `{"configurationEpoch": UUID, "endpoints": [ingestion view, …]}` |
| `GET /internal/v1/ingestion/endpoints/{endpointId}` | `200` with one ingestion view |
| `GET /internal/v1/delivery/endpoints` | `200` with `{"configurationEpoch": UUID, "endpoints": [delivery view, …]}` |
| `GET /internal/v1/delivery/endpoints/{endpointId}` | `200` with one delivery view |

- Lists hold every endpoint, `DISABLED` and `DELETED` ones included: a deleted endpoint stays as a tombstone, so copies learn of the deletion. They are ordered by `endpointId` and not paged; a list is an object so that a page cursor can be added later.
- `configVersion` starts at 1 and rises by 1 with every change to an endpoint. A consumer applies a view only if its `configVersion` is higher than the one it holds.
- `configurationEpoch` (added in M1-5, TD-18) is a random UUID created with Management's database. Every list and every view carries it, read in the same transaction as the endpoints. Another epoch than the one a consumer holds means Management's database was reset or restored, so versions may have started again: the consumer replaces its whole copy from that list instead of comparing versions, and endpoints the list no longer has become tombstones.
- Since M1-5 Management also publishes `endpoint.changed` ([contract](endpoint-changed-v1.md)) after every change, so consumers fetch the one view at once instead of waiting for their next reconciliation.
- Responses are `application/json`. The examples use the development seed's IDs and made-up token values.

### Ingestion view

| Field | Type | Meaning |
| --- | --- | --- |
| `endpointId` | UUID | The endpoint |
| `configVersion` | integer | Version of this configuration |
| `status` | `ACTIVE`, `DISABLED` or `DELETED` | Only `ACTIVE` endpoints accept webhooks |
| `sourceType` | `GENERIC` | `GITHUB` arrives in M2 |
| `ingestTokenSha256` | string | The hash of the ingest token, never the token |
| `configurationEpoch` | UUID | The ID of Management's database (M1-5) |

`ingestTokenSha256` is **SHA-256 over the token's UTF-8 bytes, as 64 lowercase hexadecimal characters**.

- To store it in `endpoint_replica.ingest_token_sha256 bytea`, decode the hexadecimal to its 32 bytes, for example with `HexFormat.of().parseHex(value)`.
- To match a webhook, compute SHA-256 over the UTF-8 bytes of the `{token}` in `/hooks/{token}` and look up those 32 bytes.
- **The token's shape is a contract (S13):** the edge routes a webhook only when the token is 43 to 64 characters from `A`–`Z`, `a`–`z`, `0`–`9`, `-` and `_` (URL-safe Base64 without padding), and answers `404` to any other. The development seed already refuses another shape; Management's token generator (M1-5) produces 32 random bytes in URL-safe Base64 (43 characters).
- To check the development seed's value by hand, without the token in any argument: `sed -n 's/^HOOKFERRY_DEV_SEED_TOKEN=//p' deploy/.env | tr -d '\n' | sha256sum`.

```json
{
  "endpoints": [
    {
      "endpointId": "edc2df1c-cc35-4cef-a36d-48edc088de06",
      "configVersion": 1,
      "status": "ACTIVE",
      "sourceType": "GENERIC",
      "ingestTokenSha256": "50089b62e3e055198ea7a9b04b597203e56cc6a080b90aeb0a5a532922138910",
      "configurationEpoch": "0b7c1f6e-2d4a-4e8b-9c3f-5a6d7e8f9012"
    }
  ],
  "configurationEpoch": "0b7c1f6e-2d4a-4e8b-9c3f-5a6d7e8f9012"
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
| `maxAttempts` | integer, 1 to 20 | How often a webhook is sent at most, the first time included (M2-2) |
| `timeoutSeconds` | integer, 1 to 30 | The deadline of one attempt (M2-2) |
| `maxConcurrentAttempts` | integer, 1 to 16 | How many are being sent at the same moment at most (M2-2). Delivery uses 7, 10 and 5 for settings it does not get |
| `configurationEpoch` | UUID | The ID of Management's database (M1-5) |

```json
{
  "endpointId": "edc2df1c-cc35-4cef-a36d-48edc088de06",
  "projectId": "421da14a-2bca-4fd7-b7d5-954265e1f82b",
  "name": "Development endpoint",
  "configVersion": 1,
  "status": "ACTIVE",
  "destinationUrl": "http://localhost:8099/hook",
  "maxAttempts": 7,
  "timeoutSeconds": 10,
  "maxConcurrentAttempts": 5,
  "configurationEpoch": "0b7c1f6e-2d4a-4e8b-9c3f-5a6d7e8f9012"
}
```

## Errors

Errors are RFC 9457 Problem Details (`application/problem+json`) with `type`, `title`, `status`, `detail`, `instance` and `correlationId`; `correlationId` equals the response's `X-Correlation-ID` header.

| Status | `type` | When |
| --- | --- | --- |
| 400 | `urn:hookferry:problem:bad-request` | `endpointId` is not a UUID, or the path is malformed (for example it contains `;`) |
| 401 | `urn:hookferry:problem:unauthenticated` | No token, or an invalid one; `unauthorized` before M1-4 |
| 403 | `urn:hookferry:problem:forbidden` | A valid token without the scope `config.read`, or a path or method without a rule |
| 404 | `urn:hookferry:problem:endpoint-not-found` | No endpoint has this ID |
| 500 | `urn:hookferry:problem:internal-server-error` | Anything unexpected, for example the database is down |
| 503 | `urn:hookferry:problem:token-keys-unavailable` | The token's key is not cached and the realm's key set cannot be fetched, for example while Keycloak is down; retry later |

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

- asks Keycloak (`HOOKFERRY_TOKEN_URI`) for its service account's token by the client-credentials grant, with its secret in HTTP Basic, when it holds no token valid for at least 60 more seconds; a `401` or `403` from Management drops the token it held. Without a token it does not call Management, and the run fails with `TOKEN_UNAVAILABLE`;

- sends `X-Correlation-ID` with a new UUID per call, so both services' log lines for one call share it;
- reads only a `200` answer: any other status, a redirect or `206` included, fails the run without reading the body, and a redirect is never followed;
- reads the JSON with the types documented above and no conversion: `configVersion` must be a JSON integer (`8`, not `8.0`, `8.9` or `"8"`), every other field a JSON string, and a key must not repeat within an object;
- checks the whole list before applying any of it, and rejects the whole list if one endpoint has a missing field, a malformed UUID, a `configVersion` below 1, a `status` or `sourceType` it does not know, an `ingestTokenSha256` that is not 64 lowercase hexadecimal characters, or an `endpointId` (or, for Ingestion, a hash) that appears twice;
- applies, in one transaction, only views whose `configVersion` is higher than the one it holds, and never deletes a row;
- since M1-5, stores the list's `configurationEpoch`. When a list carries another epoch than the one held, it stores every endpoint of the list whatever its version and turns every endpoint the list no longer has into a `DELETED` tombstone, in the same transaction. The first epoch a replica sees is adopted without a replacement; a list without one, from a Management older than M1-5, is applied as before.

Since M1-5 each consumer also fetches a single view after an [`endpoint.changed`](endpoint-changed-v1.md#consuming) message, and applies it only if it comes from the epoch the replica holds.

Delivery, when it stores an endpoint, settles that endpoint's `QUEUED` runs in the same transaction: all are cancelled if it is no longer `ACTIVE`, and those whose destination is not its destination now if it is. A run `IN_PROGRESS` finishes its attempt against its own destination

## Compatibility

Within version 1, fields are only ever added, and consumers ignore fields they don't know. A breaking change becomes `/internal/v2`, served alongside version 1 until both consumers have moved.

A new `status` or `sourceType` value is not an added field: a consumer that does not know it rejects the whole list and keeps its last state. So a new value, such as `GITHUB` in M2, ships to Management and its consumers in the same release.

## Try it

With the local infrastructure, Keycloak (after `deploy/keycloak/install.sh`) and Management running on this machine, in Git Bash from the repository root. Management run from the IDE needs `HOOKFERRY_JWK_SET_URI=http://127.0.0.1:8180/auth/realms/hookferry/protocol/openid-connect/certs`, because `keycloak` resolves only inside Compose.

```bash
internal_api() {
  sed -n 's/^HOOKFERRY_INGESTION_CLIENT_SECRET=\(.*\)/user = "hookferry-ingestion:\1"/p' deploy/.env |
    curl -s -K - -d grant_type=client_credentials \
      http://127.0.0.1:8180/auth/realms/hookferry/protocol/openid-connect/token |
    sed -n 's/.*"access_token":"\([^"]*\)".*/Authorization: Bearer \1/p' |
    curl -s -H @- "http://127.0.0.1:8091$1"
}
internal_api /internal/v1/ingestion/endpoints
internal_api /internal/v1/delivery/endpoints
curl -s -i http://127.0.0.1:8091/internal/v1/delivery/endpoints     # 401 without a token
```

Never put the secret or the token in a command's arguments, as in `curl -H "Authorization: Bearer $TOKEN"`: other programs on the machine, and on most systems other users, can read a running program's arguments (`ps`, Task Manager, `/proc/<pid>/cmdline`). `internal_api` hands the secret to curl as a config line on standard input (`-K -`), and the token from Keycloak's answer to the second curl as a header on standard input (`-H @-`), so neither is in an argument or a shell variable. Each call asks for a new token. Define it once per Git Bash session, from the repository root. Windows PowerShell 5.1 changes what it pipes to `curl.exe`, so use Git Bash for these calls.

The OpenAPI description (springdoc) is not generated yet; this page is the contract until it is.
