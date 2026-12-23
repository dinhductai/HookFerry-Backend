# Management admin API, version 1

Projects and endpoints, for the Operations app (M1-5, FR-5 to FR-7). Management serves it under `/api/management`; the browser reaches it only through the BFF, which relays a fixed list of routes at the same paths with the operator's session ([ADR 0011](../adr/0011-endpoint-changes-reach-the-replicas-through-an-outbox.md)). The OpenAPI 3.1 description is at Management's `/v3/api-docs` and `/v3/api-docs.yaml`, for the same token; there is no Swagger UI.

## Access

| Caller | Needs | Otherwise |
| --- | --- | --- |
| Management, directly | A Keycloak access token with the audience `hookferry-management` and the realm role `hookferry-admin` | `401` without a valid token, `403` without the role. A service-account token (`config.read`) gets `403` |
| The BFF's routes | A session, the role `hookferry-admin`, and for a change the CSRF token in `X-XSRF-TOKEN` | `401`, `403` |

The BFF passes on the body (at most 16 KiB, else `413`), `Content-Type`, `Accept` and `If-Match`, and passes back `ETag` and `Location`. Any other path gets `404` and any other method `405`, and neither reaches Management.

## Versions and If-Match

Every project and endpoint has a `version`, also sent as its `ETag` (`"3"`). A change must send the version it read in `If-Match`:

| `If-Match` | Answer |
| --- | --- |
| Missing | `428` `version-required` |
| Not the current version, or not a single quoted number | `412` `version-mismatch`: read it again |
| The current version | The change, and the new `ETag` |

An endpoint's `version` is its `config_version`: each change raises it by 1, and Ingestion and Delivery apply it within about a second through `endpoint.changed` ([contract](endpoint-changed-v1.md)), or at their next reconciliation, at most 60 s later.

## Projects

| Request | Answer |
| --- | --- |
| `GET /api/management/projects` | `200` `{"projects": [project, …]}`, by name |
| `POST /api/management/projects` with `{"name"}` | `201`, the project, `Location` and `ETag` |
| `GET /api/management/projects/{projectId}` | `200`, the project and `ETag` |
| `PATCH /api/management/projects/{projectId}` with `{"name"}` and `If-Match` | `200`, the project and `ETag` |
| `DELETE /api/management/projects/{projectId}` with `If-Match` | `204`. Every endpoint of the project is deleted with it |

A project is `{"id", "name", "version", "createdAt"}`. A deleted project is kept as a row marked deleted, which the API no longer shows (`404`).

## Endpoints

| Request | Answer |
| --- | --- |
| `GET /api/management/projects/{projectId}/endpoints` | `200` `{"endpoints": [endpoint, …]}`, by name, without deleted ones |
| `POST /api/management/projects/{projectId}/endpoints` with `{"name", "destinationUrl"}` and, optionally, the delivery settings (M2-2) | `201`, an `ACTIVE` `GENERIC` endpoint with a new token, `Location` and `ETag` |
| `GET /api/management/endpoints/{endpointId}` | `200`, the endpoint and `ETag` |
| `PATCH /api/management/endpoints/{endpointId}` with any of `"name"`, `"destinationUrl"` and the delivery settings, and `If-Match` | `200`; a field left out is kept |
| `POST /api/management/endpoints/{endpointId}/disable` with `If-Match` | `200`, `DISABLED`: Ingestion refuses its webhooks |
| `POST /api/management/endpoints/{endpointId}/enable` with `If-Match` | `200`, `ACTIVE` |
| `POST /api/management/endpoints/{endpointId}/rotate-token` with `If-Match` | `200` with the new token. The old one stops working once the replicas have the change, with no grace period |
| `DELETE /api/management/endpoints/{endpointId}` with `If-Match` | `204`. The endpoint stays as a tombstone the API no longer shows; its stored events are kept (TD-72) |

An endpoint is `{"id", "projectId", "name", "sourceType", "status", "ingestToken", "destinationHost", "destination", "maxAttempts", "timeoutSeconds", "maxConcurrentAttempts", "version"}`. Every field is always present.

- `ingestToken` is 32 random bytes in URL-safe Base64 without padding (43 characters), the shape the edge routes. It is shown so the operator can configure the provider; Management stores it encrypted with the installation key, beside its SHA-256 (M1-8, ADR 0014). A new token never equals an old one, so a token never moves between endpoints (TD-15).
- **The destination is write-only once saved** (FR-51, M1-7, ADR 0013). A request sends the full `destinationUrl`; no answer ever holds it, since its path or query may hold credentials (Slack's path, a `?key=` parameter). An answer holds instead:
  - `destinationHost`: the host in lower case, with its port when it is not the scheme's default, such as `hooks.example.com` or `localhost:8443`;
  - `destination`: for display, the scheme and that host, then `/…` when the URL has a path, a query or a fragment, otherwise `/`, such as `https://hooks.example.com/…`.
- **Delivery settings (M2-2):** `maxAttempts` (how often a webhook is sent at most, the first time included), `timeoutSeconds` (the deadline of one attempt) and `maxConcurrentAttempts` (how many are being sent at the same moment at most). A change raises the version and reaches Delivery like any other; it applies from the next attempt, also to webhooks already waiting, and cancels none.
- To change the destination, send a whole new `destinationUrl`. It is never logged, and an error never quotes it.

## Validation

| Value | Rule |
| --- | --- |
| `name` | 1 to 100 characters after trimming, no control characters |
| `destinationUrl` | An absolute `http` or `https` URL with a host, a port from 1 to 65535 if given, no user name or password, at most 2,048 characters, whose host resolves to no address the SSRF guard refuses (M1-6): never a metadata, multicast or reserved address, and no loopback, private or link-local address unless `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=true`. If `HOOKFERRY_DELIVERY_ALLOWED_HOSTS` lists hosts, the host must be one of them. A host that does not resolve yet is saved: Delivery checks every address again before each attempt |
| `maxAttempts` | A whole number from 1 to 20; 7 if not given when creating |
| `timeoutSeconds` | A whole number from 1 to 30; 10 if not given when creating |
| `maxConcurrentAttempts` | A whole number from 1 to 16; 5 if not given when creating |

## Errors

RFC 9457 Problem Details (`application/problem+json`) with `type`, `title`, `status`, `detail`, `instance` and `correlationId`.

| Status | `type` (after `urn:hookferry:problem:`) | When |
| --- | --- | --- |
| `400` | `invalid-request` | A rule above is broken; `detail` says which |
| `404` | `project-not-found`, `endpoint-not-found` | Unknown or deleted |
| `412` | `version-mismatch` | Another change came first |
| `428` | `version-required` | No `If-Match` on a change |
