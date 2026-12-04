---
name: security
description: "Security rules for the HookFerry backend: secrets, authentication and role or scope authorization, input validation, SQL injection, SSRF, safe logging and error responses, least privilege, containers and dependencies. Use when touching endpoints, authentication, outbound HTTP, persistence, logging, configuration, Dockerfiles, Compose files or dependencies in HookFerry-Backend."
---

# Security (backend)

Follow the approved security baseline in the architecture doc. When unsure, deny by default and ask.

## Secrets

- Never hardcode or commit secrets. Read them from environment variables or Compose secret files; Vault applies only in the opt-in `secrets` profile.
- `.env` is git-ignored; `.env.example` contains placeholders only.
- Ingest tokens leave Management only as SHA-256 hashes. Compare secrets in constant time with `MessageDigest.isEqual`.

## Authentication and authorization

- Every protected service is an OAuth2 resource server that validates issuer, audience and expiry (from M1-4).
- Then authorize explicitly. Authentication alone is never enough:
  - Dashboard APIs need the realm role `hookferry-admin`, mapped from Keycloak's `realm_access.roles`.
  - Management's internal API needs the scope `config.read`, granted only to the Ingestion and Delivery service accounts.

```java
http.authorizeHttpRequests(auth -> auth
        .requestMatchers("/internal/**").hasAuthority("SCOPE_config.read")
        .requestMatchers("/api/**").hasRole("hookferry-admin")
        .anyRequest().denyAll());
```

- Until M1-4, the skeleton protects `/internal/**` with the shared internal token, compared in constant time.
- The webhook endpoint follows its own rules (the token in the path, and GitHub signatures from M2); it never accepts dashboard credentials.
- Every new endpoint gets an explicit rule, plus tests for 401 and 403.

## Input handling

- Validate at the edge with Bean Validation. Enforce size limits while reading the body, not only from `Content-Length`.
- SQL only through `JdbcClient` named parameters, never string concatenation. Dynamic sort columns come from an allow-list.
- Webhook bodies and headers are untrusted: store them as bytes and never evaluate or interpret them.

## Outbound HTTP (SSRF)

- Skeleton: the destination host must be in `HOOKFERRY_DELIVERY_ALLOWED_HOSTS`.
- From M1-6: Apache HttpClient 5 with a validating DNS resolver. Every resolved address is checked against blocked ranges: loopback, private, link-local (including 169.254.169.254), unique-local IPv6, multicast, 100.64.0.0/10, and IPv4-mapped IPv6. The only exception is when the private-destination setting allows them. Connect only to checked addresses.
- Never follow redirects. Keep TLS verification on. Always set timeouts.
- Never send internal headers (`traceparent`, `X-Correlation-ID`, cookies) to destinations.

## Logging and errors

- Never log bodies, secrets, tokens, cookies, `Authorization` values, webhook ingest tokens or destination credentials. Mask sensitive headers and query strings.
- The Nginx edge writes one JSON access-log line per request with a fixed route label (`webhook`, `delivery-api`, `operations`, `shell` or `refused`), never the path, query string, request line, `Referer`, `User-Agent`, `Authorization` or `Cookie` values. Its error log stays at `crit`, because at `error` Nginx quotes the request line, webhook token included (TD-51). The Shell and Operations images log no requests.
- Problem Details carry a correlation ID, never stack traces, SQL or internal hostnames.

## Least privilege and containers

- One database user per service, owning only its own database; no superuser at runtime.
- Internal APIs sit under `/internal/**` and are never routed by Nginx.
- Images are pinned to a version tag and its verified multi-platform index digest (`postgres:18.7-alpine@sha256:…`), run as a non-root user, and have no secrets baked in. Only needed ports are published, bound to `127.0.0.1` in development.

## Dependencies

- Use only approved, pinned dependencies. Before proposing a new one, check its maintenance, licence and known vulnerabilities.
- Keep Spring Boot and Spring Cloud on current patch releases.
- Pin GitHub Actions to full commit SHAs with the release in a comment (`uses: actions/checkout@<sha> # v7.0.1`), never to a tag or branch. Dependabot proposes updates weekly.
- The Maven Wrapper keeps the Maven distribution's SHA-256 (`distributionSha256Sum`); update it whenever the Maven version changes.

## Checklist

- [ ] No secret in code, configuration, tests, logs or docs.
- [ ] Every endpoint has an authorization rule, with 401 and 403 tests.
- [ ] Inputs are validated and bounded, and SQL is parameterised.
- [ ] Outbound calls follow the SSRF rules.
- [ ] Logs and error responses leak nothing sensitive.
