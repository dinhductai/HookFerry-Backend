# 0010. The services check Keycloak tokens; Ingestion and Delivery call Management with service-account tokens, and the BFF relays the operator's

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
- (Pull request B, 13 Dec 2026.) Spring's refresh-token provider refreshes a token that expires within its clock skew, and its default failure handler removes the authorized client from the session on `invalid_grant`; a refresh Keycloak cannot answer at all also ends as a `ClientAuthorizationException`, with `invalid_token_response`. Keycloak answers `invalid_grant` to a refresh once the user's Keycloak sessions have ended.
- (Pull request B.) The `hookferry-bff` client's access tokens carry the audiences `hookferry-delivery` and `hookferry-management` and, through the `roles` scope with the client's scope limited to `hookferry-admin`, that one realm role in `realm_access.roles` when the user has it; never `config.read`.
- `spring-boot-starter-security-oauth2-client` would apply Boot's web security to Ingestion, whose webhook path must keep its own rules.

## Decision

**Management is a resource server** (`spring-boot-starter-security-oauth2-resource-server`). Its `JwtDecoder` is built from the key-set URL (`HOOKFERRY_JWK_SET_URI`), never by discovery, so Management starts while Keycloak is down; keys are fetched on the first token, cached, and fetched again for an unknown `kid`, through a JDK HTTP client with 2 s and 5 s timeouts and no redirects. A token must have the issuer `HOOKFERRY_ISSUER_URI` (the public one), the audience `hookferry-management`, and a valid time with 30 s of skew; `/internal/**` then needs `SCOPE_config.read`. Everything else is denied, as before.
- No token or an invalid one gets 401 `unauthenticated` with `WWW-Authenticate: Bearer` and no reason; the reason's type is logged at DEBUG, never the token.
- A valid token without the scope gets 403 `forbidden`.
- Keys that cannot be fetched give 503 `token-keys-unavailable`, logged as a warning: the caller retries, as it does for a Management that is down.

**Ingestion and Delivery are token clients** (the `spring-security-oauth2-client` library, not the starter). Each asks for its own service account's token with the client-credentials grant (`client_secret_basic`, `HOOKFERRY_INGESTION_CLIENT_SECRET` or `HOOKFERRY_DELIVERY_CLIENT_SECRET`) at `HOOKFERRY_TOKEN_URI`, through `OAuth2ClientHttpRequestInterceptor` on the existing `ManagementConfigClient`. The token is cached in memory until 60 s before it expires; a 401 or 403 from Management drops it. Only the reconciler asks Keycloak, so the webhook and delivery paths never wait on it. Without a token the run fails with the reason `TOKEN_UNAVAILABLE`, logged with Keycloak's status and OAuth error code only, and the replicas keep their last state. Each service refuses to start without a secret of at least 32 URL-safe characters. Ingestion verifies no token: it has no API a token protects.

**Keycloak.** `install.sh` sets the two secrets on their clients at every run, the realm's access tokens to 5 minutes, and the realm's SSO timeouts to the BFF's session timeouts, so a refresh token lives as long as the BFF's session (TD-70).

**One stack.** Every service now needs Keycloak, so Keycloak, its database step and Redis move into the `app` profile and the `auth` profile is removed. The services wait for Keycloak to start, for ordering only (`required: false`, no health condition): they start and run while it is down.

**Delivery is a resource server for its query API** (pull request B), built as Management's is: keys from `HOOKFERRY_JWK_SET_URI`, never discovery, the issuer `HOOKFERRY_ISSUER_URI`, 30 s of skew, and the same 401, 403 and 503 answers. A token must name the audience `hookferry-delivery`, and `/api/delivery/**` and the OpenAPI documents then need the realm role `hookferry-admin`, mapped from `realm_access.roles` to `ROLE_hookferry-admin`; a scope grants no authority. Only health and the RFC 9728 metadata are open; everything else is denied. A caller with the role gets Spring MVC's own 404 and 405 within the API's paths, so the operator sees why a request failed, while anyone else learns nothing of which paths exist.

**The BFF relays the operator's access token** (pull request B) as `Authorization: Bearer` on every request it passes to Delivery, taken from the session's authorized client through `DefaultOAuth2AuthorizedClientManager`:
- It refreshes the token with the session's refresh token when it expires within 60 s, through a JDK HTTP client with 2 s and 5 s timeouts and no redirects, and saves the new tokens to the session, so to Redis. The relay's log line says `tokenRefreshed: true` or `false`; no line holds a token.
- Keycloak refuses the refresh (`invalid_grant`: the user's Keycloak sessions ended or expired): the BFF ends its own session and answers 401 `unauthenticated`, so the Shell shows its sign-in page, and `/api/session` answers 401 too.
- Keycloak cannot be reached or answers with anything else: 503 `provider-unavailable`, and the session is kept; the next request tries again.
- Before any of this, the BFF checks the role `hookferry-admin` in the session's ID-token roles and answers 403 `forbidden` without calling Delivery, so a user without the role never makes Delivery check a token. Delivery's own 401 or 403 is relayed as it is.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Keep the shared token, one per service | No Keycloak dependency for the sync | A secret store of our own; no audience or expiry; the architecture names OAuth2 | Contradicts the approved architecture |
| Management and Delivery on the `edge` network, keys from the public issuer by discovery | No separate key-set and token addresses | Widens what both can reach (TD-58); discovery at startup makes Keycloak a start dependency | Q7: fixed addresses on `default` |
| The OAuth2 client starter in Ingestion and Delivery | Configuration in properties | Boot's web security would lock Ingestion's webhook path and Delivery's API | The library alone does what is needed |
| Keep the `auth` profile opt-in | Smaller stack for some runs | `app` alone could sync no configuration and serve no dashboard | Q1: one stack |
| Answer 401 when the key set cannot be fetched | Spring's default intent | Tells a valid caller its token is bad; the default actually gives 500 | 503 says retry, which is true |
| The BFF relays without refreshing; the Shell signs in again at expiry | No refresh code | A 5-minute token would end every dashboard visit after 5 minutes | The session lasts 30 minutes idle; the token must keep up |
| End the session on any failed refresh | One rule | A Keycloak restart would sign every operator out | Only Keycloak's refusal ends the session; an outage gives 503 |
| Only Delivery checks the role | One check | Every request of a user without the role reaches Delivery | The BFF already holds the roles; checking both is defence in depth |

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
  - With Keycloak down, the dashboard keeps working only until the session's access token is within 60 s of expiry (at most 5 minutes), and Delivery restarted meanwhile cannot fetch keys: both answer 503 until Keycloak is back.
  - An operator whose Keycloak sessions an administrator ends keeps the dashboard until the BFF next refreshes, at most about 4 minutes: Delivery checks the token's signature and time, not Keycloak's session.
- **Risks and follow-ups:** the frontend's session-scoped data, TLS between the services (M1-8), JSON sessions moved to M1-12 (TD-69).

## Verification

- Integration tests: Management against a WireMock key set, with tokens signed by a key made for the run: wrong issuer, audience, key, algorithm, expiry and not-before, a missing scope, the old shared token, and the key set down. Ingestion and Delivery against a WireMock Keycloak: the grant and its credentials, reuse, a new token after a refusal, Keycloak refusing or down, webhooks accepted meanwhile.
- Integration tests (pull request B): Delivery against a WireMock key set, with the same bad tokens plus a service account's, tokens without the role or without `realm_access`, and every path without a rule. The BFF against a WireMock Keycloak and Delivery: the token relayed, refreshed once and kept, a refused refresh ending the session, Keycloak down or answering 503 keeping it, and a user without the role refused before Delivery.
- The stack run (`deploy/verify`): R1 no container gets the shared token; R2 the secrets and token lifespan Keycloak holds; R3 real tokens at Delivery from inside Compose's network: none, a service account's and a user's without the role refused, the operator's answered; R4 real tokens from Keycloak and Management's answers to them, the operator's refused with 403; R5 a user without the role signs in and the BFF refuses it without calling Delivery; R6 with 30-second tokens the dashboard keeps working through refreshes, and after an administrator ends the user's Keycloak sessions the next request and `/api/session` get 401; R7 Keycloak stopped: the dashboard keeps answering while the token is valid, then the services restarted. R3, R5 and R6 change the disposable stack only for their duration: a temporary user, the BFF client's password grant (so the run can ask for tokens as the BFF's client), and the 30-second lifespan; the run completes the administrator's first sign-in on the admin port to make these changes.
