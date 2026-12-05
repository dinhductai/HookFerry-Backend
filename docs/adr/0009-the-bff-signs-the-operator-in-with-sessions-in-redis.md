# 0009. The BFF signs the operator in through Keycloak, with server-side sessions in Redis

- **Status:** Proposed
- **Date:** 2026-12-05
- **Deciders:** project owner
- **Related:** M1-3; [ADR 0007](0007-the-bff-relays-the-dashboard-api-to-delivery.md), whose relay this protects; [ADR 0008](0008-keycloak-in-the-auth-profile-behind-the-edge.md), whose realm and issuer it uses; M1-4 (roles checked, tokens relayed to the services) builds on it; TD-57, TD-59, TD-63, TD-65, TD-67 to TD-71

## Context

Until M1-3 the dashboard and its API answer anyone who reaches the edge. The plan signs the operator in at the BFF, so that the browser never holds a token: the BFF is a confidential OpenID Connect client, and the browser only carries an opaque session cookie. It must:
- protect every dashboard API path, and answer a request without a session with 401 Problem Details, never a redirect the Shell's API client would follow;
- keep the tokens on the server, and the session across restarts of the BFF;
- protect every request that changes state against cross-site request forgery;
- end the Keycloak session when the operator signs out, so the next sign-in asks for the password again;
- keep working, with a clear error, when Redis or Keycloak is down, and never touch the webhook path.

Facts checked while building it, on 5 Dec 2026 with Spring Boot 4.2.0 (Spring Security 7.2.0, Spring Session 4.2.0) and Keycloak 26.8.2:
- Keycloak puts realm roles only in the access token by default, and the client `hookferry-bff` has `fullScopeAllowed: false`: without a scope mapping and an ID-token mapper, the BFF sees no role.
- Spring Security's firewall refuses a path with a semicolon with 400 before any route; the BFF's error page turns that into Problem Details.
- Spring Session's default Redis repository needs no `CONFIG` command and no keyspace events, so Redis can stay locked down.
- With a pipe, `sh` stays process 1 in Redis's container and ignores the stop signal (10 s to stop); a here-document lets `exec` make `redis-server` process 1 (under 1 s).

## Decision

**Sign-in.** The BFF builds the client registration `keycloak` from the issuer, with no discovery request, so it starts while Keycloak is down. Its paths are all under `/api/`, the only prefix the edge sends to it:
- `GET /api/auth/login?returnTo=<path>` starts the authorization code flow with PKCE `S256`, state and nonce. `returnTo` is kept only if it is a plain dashboard path (one leading `/`, printable ASCII without `\`, at most 512 characters, never `/api` or `/auth`); anything else becomes `/`.
- `GET /api/auth/callback` exchanges the code (`client_secret_basic`) and redirects to the kept path, built from `HOOKFERRY_DASHBOARD_URL`, never from the request's `Host`. A failure redirects to `/login?error=provider-unavailable` or `sign-in-failed`, never with Keycloak's text.
- `GET /api/session` answers `{ "username", "roles" }` from the ID token, or 401.
- `POST /api/auth/logout` ends the session and deletes the cookie, then ends the Keycloak session **back-channel**: the BFF posts the refresh token with its client credentials to Keycloak's logout endpoint, and answers `{ "providerSignedOut": true | false }`.

**Session.** Spring Session in Redis: the security context and the authorized client (access and refresh tokens) live there, serialized by the JDK. The cookie `HOOKFERRY_SESSION` is `HttpOnly`, `SameSite=Lax`, `Path=/`, and `Secure` once the dashboard has TLS (`HOOKFERRY_COOKIE_SECURE`, M1-8). The session ID changes at sign-in. A session ends after 30 minutes unused (`HOOKFERRY_SESSION_IDLE_TIMEOUT`, Redis's TTL) or 8 hours after it began however active (`HOOKFERRY_SESSION_ABSOLUTE_TIMEOUT`, a filter). The realm's SSO timeouts are set to the same values.

**Deny by default.** Every path but `GET /api/session`, the health endpoints and the error page needs a session; without one, 401 Problem Details `unauthenticated`, and no session is created. Roles are not checked yet (M1-4).

**CSRF.** Spring Security's single-page-application support: the cookie `XSRF-TOKEN`, readable by the Shell, and the header `X-XSRF-TOKEN` on every `POST`, `PUT`, `PATCH` and `DELETE`; without it, 403 Problem Details `csrf-token-invalid`. `OPTIONS` gets 405 from the BFF as from the edge (TD-59).

**Redis.** `redis:8.10.3-alpine`, pinned by digest, in the `auth` profile: its image's user, a read-only root, no capabilities, 64 MiB; no snapshot and no append-only file; `maxmemory 48mb` with `noeviction`, so a full Redis refuses new sessions rather than dropping existing ones. The password reaches `redis-server` on standard input, never as an argument. The BFF's readiness includes Redis; its liveness, the container's health check, does not.

**Failures.**
- Redis down: the API answers 503 `session-store-unavailable`, and the sign-in pages send the browser to `/login?error=session-store-unavailable`. The BFF stays up and recovers by itself. Webhooks never touch Redis.
- Keycloak down: sign-in fails with `provider-unavailable`; existing sessions keep working.
- Redis restarted: every session is gone (nothing is persisted), and the operator signs in again.

**Install or update.** `deploy/keycloak/install.sh` runs at every install and update. Through a temporary bootstrap account, deleted even when a step fails, it sets the BFF client's secret (`HOOKFERRY_BFF_CLIENT_SECRET`), its redirect URI, its role scope and ID-token roles, and the realm's SSO timeouts, and it turns off the realm's required action `VERIFY_PROFILE`, which would otherwise ask the operator for an email address and a name at the first sign-in. Once, it creates the dashboard user (`HOOKFERRY_DASHBOARD_USERNAME`, default `operator`) with the role `hookferry-admin` and a one-time password printed once.

**Edge.** `/api/` takes `GET`, `HEAD` and `POST`; the BFF decides the rest. A page opened as `localhost` or `127.0.0.1` is redirected (302) to `hookferry.localhost`, the host of the session cookie and of Keycloak's issuer; `/api/` keeps answering on every allowed `Host`. The access log labels the BFF's sign-in paths `auth-login` and the session view `session`.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Front-channel sign-out: the BFF answers Keycloak's end-session URL with `id_token_hint`, and the Shell navigates there (the M1-3 card's first design) | Keycloak's own confirmation page; works without the refresh token | The ID token travels in a URL, into the browser's history and the edge's view of the request target | Back-channel needs no token in the browser at all; `providerSignedOut: false` reports the rare case where Keycloak could not be reached |
| Tokens in the browser (a public client, or the tokens in cookies) | No server-side state | A token readable by scripts or sent with every request; the plan puts the tokens in the BFF | The BFF pattern is the plan's decision |
| Sessions in PostgreSQL | No new container | The BFF would need a database and credentials; Spring Session JDBC polls for expiry | Redis is the plan's store and expires keys itself |
| JSON serialization of the session | Readable in Redis; survives class changes | Spring Security's Jackson mixins must be checked against Jackson 3 | JDK serialization now; revisit with M1-4 (TD-69) |
| Spring's default paths (`/oauth2/authorization/…`, `/login/oauth2/code/…`) | No customization | Two more edge routes, and paths the Shell's deep links could collide with | One prefix, `/api/`, for everything the BFF serves |
| Redis ACL users | Finer rights | One client only | A password is enough for one client |

## Consequences

- **Positive:**
  - No token reaches the browser, a URL or a log; the browser holds an opaque, `HttpOnly` cookie only.
  - Every dashboard API path needs a session, and every state change the CSRF token.
  - A restart of the BFF keeps the operator signed in; a Redis outage gives a clear 503, never a 500, and leaves webhooks untouched.
  - Every install and update brings the realm's BFF client in line with the repository (part of TD-63).
- **Trade-offs accepted:**
  - The dashboard now needs the `auth` profile: with `--profile app` alone, the API answers 401 or 503.
  - A restart of Redis signs everyone out.
  - Each run of `install.sh` stops and starts Keycloak once, for its bootstrap account (TD-71).
  - The realm's SSO timeouts are fixed at the BFF's defaults, not read from the BFF's settings (TD-70).
  - Sessions are JDK-serialized: an update that changes the stored classes signs everyone out (TD-69).
  - When Redis is down during a sign-in, Spring Security logs the failure at ERROR with its message (TD-68).
- **Follow-ups:** the Shell's sign-in page, session context and CSRF header (HookFerry-Frontend, M1-3); role checks and token relay (M1-4); `Secure` cookies with TLS (M1-8).
