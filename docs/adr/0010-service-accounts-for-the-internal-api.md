# 0010. The services check Keycloak tokens; Ingestion and Delivery call Management with service-account tokens

- **Status:** Proposed
- **Date:** 2026-12-06
- **Deciders:** project owner
- **Related:** M1-4; [ADR 0008](0008-keycloak-in-the-auth-profile-behind-the-edge.md), whose realm, clients and `auth` profile this changes; [ADR 0009](0009-the-bff-signs-the-operator-in-with-sessions-in-redis.md), whose session the token relay uses; TD-11, TD-45, TD-46, TD-69, TD-70

## Context

Until M1-4, Management's internal API is protected by one shared token, `HOOKFERRY_INTERNAL_TOKEN`, that Ingestion and Delivery both send (TD-11): Management cannot tell them apart, and changing the token means restarting all three services. Delivery's query API checks nothing at all; only the BFF reaches it (TD-45, TD-46). The architecture makes every protected service an OAuth2 resource server, with each service's client ID in `aud` and `config.read` held only by the two service accounts.

Facts checked while building it, on 6 Dec 2026 with Spring Boot 4.2.0 (Spring Security 7.2.0) and Keycloak 26.8.2:
- The realm from M1-2 already has the clients `hookferry-ingestion` and `hookferry-delivery` (service accounts, default scope `config.read`), the audience client `hookferry-management`, and the scope's audience mapper. It holds no secret.
- Keycloak with `KC_HOSTNAME` set to a full URL puts the public issuer in every token, whichever address it was asked on, so Management can fetch keys from `keycloak:8080` on Compose's `default` network and still check `iss` against the public issuer.
- Spring Security 7 adds a filter that serves the RFC 9728 metadata at `/.well-known/oauth-protected-resource` to every resource server. It is public, holds only the resource's URL and supported bearer methods, and cannot be turned off; a test pins what it shows.
- By default, a failure to fetch the key set (`AuthenticationServiceException`) is rethrown and ends as a 500 from the container's error page. The bearer filter's failure handler can answer it instead.
- Spring's client-credentials support parses Keycloak's error body for a 400 only; a 401 or 503 from the token endpoint becomes `invalid_token_response` with the response as the cause.
- `spring-boot-starter-security-oauth2-client` would apply Boot's web security to Ingestion, whose webhook path must keep its own rules.

## Decision

**Management is a resource server** (`spring-boot-starter-security-oauth2-resource-server`). Its `JwtDecoder` is built from the key-set URL (`HOOKFERRY_JWK_SET_URI`), never by discovery, so Management starts while Keycloak is down; keys are fetched on the first token, cached, and fetched again for an unknown `kid`, through a JDK HTTP client with 2 s and 5 s timeouts and no redirects. A token must have the issuer `HOOKFERRY_ISSUER_URI` (the public one), the audience `hookferry-management`, and a valid time with 30 s of skew; `/internal/**` then needs `SCOPE_config.read`. Everything else is denied, as before.
- No token or an invalid one gets 401 `unauthenticated` with `WWW-Authenticate: Bearer` and no reason; the reason's type is logged at DEBUG, never the token.
- A valid token without the scope gets 403 `forbidden`.
- Keys that cannot be fetched give 503 `token-keys-unavailable`, logged as a warning: the caller retries, as it does for a Management that is down.

**Ingestion and Delivery are token clients** (the `spring-security-oauth2-client` library, not the starter). Each asks for its own service account's token with the client-credentials grant (`client_secret_basic`, `HOOKFERRY_INGESTION_CLIENT_SECRET` or `HOOKFERRY_DELIVERY_CLIENT_SECRET`) at `HOOKFERRY_TOKEN_URI`, through `OAuth2ClientHttpRequestInterceptor` on the existing `ManagementConfigClient`. The token is cached in memory until 60 s before it expires; a 401 or 403 from Management drops it. Only the reconciler asks Keycloak, so the webhook and delivery paths never wait on it. Without a token the run fails with the reason `TOKEN_UNAVAILABLE`, logged with Keycloak's status and OAuth error code only, and the replicas keep their last state. Each service refuses to start without a secret of at least 32 URL-safe characters. Ingestion verifies no token: it has no API a token protects.

**Keycloak.** `install.sh` sets the two secrets on their clients at every run, the realm's access tokens to 5 minutes, and the realm's SSO timeouts to the BFF's session timeouts, so a refresh token lives as long as the BFF's session (TD-70).

**One stack.** Every service now needs Keycloak, so Keycloak, its database step and Redis move into the `app` profile and the `auth` profile is removed. The services wait for Keycloak to start, for ordering only (`required: false`, no health condition): they start and run while it is down.

**Second step (pull request B):** Delivery becomes a resource server for its query API (audience `hookferry-delivery`, realm role `hookferry-admin`), and the BFF relays the session's access token, refreshes it before it expires, and checks the role itself first. A refresh Keycloak cannot answer gives 503 `provider-unavailable` and keeps the session; a refused one ends it with 401.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Keep the shared token, one per service | No Keycloak dependency for the sync | A secret store of our own; no audience or expiry; the architecture names OAuth2 | Contradicts the approved architecture |
| Management and Delivery on the `edge` network, keys from the public issuer by discovery | No separate key-set and token addresses | Widens what both can reach (TD-58); discovery at startup makes Keycloak a start dependency | Q7: fixed addresses on `default` |
| The OAuth2 client starter in Ingestion and Delivery | Configuration in properties | Boot's web security would lock Ingestion's webhook path and Delivery's API | The library alone does what is needed |
| Keep the `auth` profile opt-in | Smaller stack for some runs | `app` alone could sync no configuration and serve no dashboard | Q1: one stack |
| Answer 401 when the key set cannot be fetched | Spring's default intent | Tells a valid caller its token is bad; the default actually gives 500 | 503 says retry, which is true |

## Consequences

- **Positive:**
  - Management tells the two services apart, and one service's secret changes without touching the other or Management.
  - Tokens expire within 5 minutes; a leaked one is of short use, and the secret never reaches Management.
  - The webhook and delivery paths still never wait on Keycloak; with it stopped, webhooks are accepted and delivered from the replicas.
- **Trade-offs accepted:**
  - Both accounts have `config.read`, so either can still read both views.
  - Keycloak is part of every install, at about 500 MiB.
  - Configuration changes stop reaching the replicas while Keycloak is down.
  - An existing `deploy/.env` needs two new secrets and `install.sh` run again; the README's upgrade note says so.
- **Risks and follow-ups:** pull request B (Delivery, the BFF's relay and refresh), the frontend's session-scoped data, TLS between the services (M1-8), JSON sessions moved to M1-12 (TD-69).

## Verification

- Integration tests: Management against a WireMock key set, with tokens signed by a key made for the run: wrong issuer, audience, key, algorithm, expiry and not-before, a missing scope, the old shared token, and the key set down. Ingestion and Delivery against a WireMock Keycloak: the grant and its credentials, reuse, a new token after a refusal, Keycloak refusing or down, webhooks accepted meanwhile.
- The stack run (`deploy/verify`): R1 no container gets the shared token; R2 the secrets and token lifespan Keycloak holds; R4 real tokens from Keycloak and Management's answers to them; R7 Keycloak stopped and the services restarted.
