# 0005. Run every part in containers behind one Nginx edge with two loopback listeners

- **Status:** Accepted on 2026-12-04, after the owner's independent review of S13 (PR #14, merged as `daa1233`).
- **Date:** 2026-12-03
- **Deciders:** project owner
- **Related:** S13; TD-17, TD-22, TD-24, TD-26, TD-41, TD-46 (and TD-47 to TD-54, new); HookFerry-Frontend ADR 0002 (the S11 spike this replaces); [ADR 0007](0007-the-bff-relays-the-dashboard-api-to-delivery.md) changes its dashboard routing and networks: from M1-1 the edge sends `/api/` to the BFF, and Delivery is off the edge network

## Context

Until S13 the services ran from the IDE on `127.0.0.1:8091` to `8093`, and the Shell and Operations met only in the S11 spike's throwaway edge. S13 runs every part in containers, as an install on one small VPS would, while keeping what was decided before:
- the webhook path never waits on another service, and Ingestion commits before its 200 (S5, S6);
- Delivery's query API has no user authentication or authorization until M1-4 (TD-45), and Management's internal API is protected only by one Bearer token that Ingestion and Delivery share (TD-11), so neither may be exposed;
- webhook tokens and data must stay out of logs (TD-14, TD-26);
- the Shell and each Mini App are deployed independently (ADR 0002 in HookFerry-Frontend).

Facts checked while deciding, on 3 Dec 2026:
- Spring Boot 4.2.0's Tomcat remote-IP valve also reads `X-Forwarded-Host` and `X-Forwarded-Port` from a trusted proxy, and an empty `internal-proxies` trusts no one rather than falling back to Tomcat's default of every private address (tested).
- Nginx routes on the normalised URI, Tomcat on its own normalisation: a path both accept differently can be routed one way and served another (TD-26).
- At `error` level, Nginx quotes the whole request line, webhook token and query string included, for a 413, an unreachable upstream and similar.
- Readiness probes are on by default in Boot 4.2, and BusyBox `wget` is in the JRE image, so health checks need nothing added.

## Decision

Compose's `app` profile runs Management, Ingestion and Delivery from images built in this repository, the Shell and Operations from HookFerry-Frontend's images, and one Nginx edge in front of them. The edge is the only container with published ports, both bound to `127.0.0.1`: 8080 for the local dashboard and 8081 for webhooks.

**Images.** One multi-stage Dockerfile per service: the Maven Wrapper builds the service in the Temurin 21 JDK image with BuildKit's cache for `~/.m2`, Spring Boot's jar tools extract the layers, and the Temurin 21 JRE image runs `java -jar application.jar` as user 10001. Boot 4.2's `extract --layers` has no launcher option for this layout, so the plain jar launch replaces the planned `JarLauncher` entrypoint. The JVM gets 60 % of the container's memory as heap and exits on `OutOfMemoryError`. Every base image is pinned to its tag and multi-platform index digest. The frontend images are used as `hookferry-shell:local` and `hookferry-operations:local` (overridable), never pulled or built here. M1-5 adds `hookferry-management-ui:local`, served at `/apps/management/`, and lets `PATCH` and `DELETE` through to the BFF on `/api/` for Management's admin API.

**Networks and ports.**
- Compose's `default` network holds PostgreSQL, RabbitMQ, Management and, in development, the test destination. A new `edge` network holds the edge, the Shell and Operations. Ingestion and Delivery are on both.
- No service publishes a port. This deviates from the implementation plan's ports table, which publishes 8091 to 8093: a published Ingestion port would bypass the edge's limits and its source-address rule, and a published Delivery port would expose the unauthenticated API (TD-46). Runs from the IDE keep 8091 to 8093.
- Every published port is a variable with today's value as its default, so a second project can run beside the first.

**Source address (TD-22).** The edge replaces `X-Forwarded-For` with the address it saw, sets `X-Forwarded-Proto`, and removes `X-Forwarded-Host` and `X-Forwarded-Port`. Ingestion trusts `X-Forwarded-For` only from the edge's own address, as a one-address CIDR block: the edge has a fixed address outside the network's `ip_range`, so no other container can be given it. The subnet (`/28`), range and address are variables.

**Routing.** Before routing, on both listeners, the edge refuses an absolute-form or asterisk-form target (400) and a raw path holding `%`, `//`, a `.` or `..` segment, `;` or `\` (404, TD-26). It then forwards the raw target, query string included, so Nginx and Tomcat route the same string.
- **8081:** `POST /hooks/<token>`, with the token 43 to 64 characters of URL-safe Base64, goes to Ingestion. That shape is now a contract for Management's token generator (M1-5). Another method gets 405 with `Allow: POST`; anything else gets 404.
- **8080:** only for `Host` `localhost` or `127.0.0.1` (any port), against DNS rebinding; only `GET` and `HEAD`. Delivery's two query routes, exactly; `/apps/operations/` to Operations with the prefix removed; every other `/api`, `/internal`, `/actuator`, `/v3`, `/hooks`, `/error` and `/apps` path, in any letter case, gets 404; everything else goes to the Shell.

**Requests.**
- Bodies are read whole into memory, up to a fixed 1 MiB, before Ingestion is contacted. They are never written to a file, and a slow sender holds the edge, not a Tomcat thread.
- A request goes upstream once (`proxy_next_upstream off`).
- Timeouts count inactivity: 10 s between two client reads, 2 s to connect, 60 s between two upstream reads. A shorter upstream cut could answer 504 while Ingestion still commits (TD-23).
- Delivery's answers stream (`proxy_buffering off`), no response is written to a temporary file, and upstreams cannot steer the edge through `X-Accel-*` headers.
- Header names Nginx would drop (with an underscore, a dot or a plus sign) reach Ingestion as before (`underscores_in_headers on`, `ignore_invalid_headers off` on 8081).
- Upstream names are resolved again every 5 s through Docker's DNS.

**Errors and headers.** Every response the edge produces itself is Problem Details with a fixed body: no path, query string, token, upstream address or correlation ID. The types are `bad-request`, `not-found`, `method-not-allowed`, `payload-too-large`, `uri-too-long`, `request-header-too-large` (431), `edge-error`, `not-implemented`, `upstream-unavailable` (502, 503), `upstream-timeout` (504) and `http-version-not-supported`, all under `urn:hookferry:problem:`. Errors Nginx meets before it has a URI (400, 414, 505) go to internal URIs that skip the edge's checks, because a named location needs a URI. The services' own answers pass through unchanged. The edge alone sets the security headers, on every response:
- **8080:** a CSP with `'self'` sources only (no `'unsafe-inline'`, no `'unsafe-eval'`), `nosniff`, `no-referrer`, `X-Frame-Options: DENY`, a `Permissions-Policy`, and same-origin COOP and CORP;
- **8081:** `default-src 'none'; frame-ancestors 'none'`, `nosniff`, `no-referrer` and `Cache-Control: no-store`.

**Logs.**
- One JSON access line per request, with fixed route labels (`webhook`, `delivery-api`, `operations`, `shell`, `refused`), never a path, query string, header or credential.
- Request-time error messages are kept at `crit` only: at `error` they would quote the request line. This narrows what is written; it is not a redaction mechanism (TD-51).
- The Shell's and Operations' own servers log no requests, in images built from HookFerry-Frontend's S13 revision or later. Older images, from S11 or S12, write every request line, query string included, to Nginx's default access log.

**Hardening and resources.**
- The edge, Shell, Operations and the three services run unprivileged, with no capabilities, `no-new-privileges`, a read-only root and a small `/tmp` in memory.
- Memory limits: 512 MiB per service, 128 MiB for the edge and 64 MiB each for the Shell and Operations, each overridable. PostgreSQL and RabbitMQ keep no limit in S13.
- Every container's log is rotated (3 × 10 MB).
- PostgreSQL's entrypoint starts as root and its server runs as `postgres`, as the image is designed; RabbitMQ runs as `100:101` (TD-41). No container is privileged or mounts the Docker socket.

**Health and shutdown.**
- The services are ready when Spring Boot's readiness group is up. The edge's health check uses a status listener on `127.0.0.1:8079` inside its container, never published.
- The services get 60 s to stop: Delivery's dispatcher waits up to 15 s for deliveries in flight plus two 5 s margins, then the web server's graceful phase. The edge gets 15 s.
- The edge depends on what it routes to, so Compose stops it first.

**Secrets.** Each container gets only the variables it reads, written in its own `environment:`; no `env_file:`, and nothing is in the images (TD-17). Variables Compose resolves before files are merged have defaults, so infrastructure-only runs keep working. A missing secret stops Compose with the variable's name.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Publish the services' ports, as in the plan's table | Simple debugging | Bypasses the edge's limits and source rule; exposes the unauthenticated query API | TD-46, TD-22 |
| One listener for both the dashboard and webhooks | One port | A provider-facing port would carry the dashboard; the two need different headers, methods and exposure | Webhooks go public with TLS (M1-8), the dashboard not before M1-4 |
| Route on the decoded path and re-encode it | Accepts more spellings | Two decoders that must agree | TD-26: refuse instead |
| Trust the whole edge subnet, or Boot's default private ranges | No fixed address | The Shell, Operations or any local process could set the stored address | TD-22 |
| Stream webhook bodies to Ingestion (`proxy_request_buffering off`) | Less edge memory | A slow sender holds a Tomcat thread | Buffer, limit at 1 MiB, rate limits in M1-8 (TD-54) |
| `error_log warn` or `error` on 8081 | Richer diagnostics | Tokens and query strings in the log | TD-51 |
| Build the frontend images from this Compose file (`build: ../../HookFerry-Frontend`) | One command | Ties one repository to the other's folder layout | Images are the contract between the repositories |
| A registry (GHCR) now | Pull instead of build | Credentials and releases before they are needed | Later milestone |
| A separate network per service | Finer separation | More Compose; no authorization either way | Networks separate by membership only |

## Consequences

- **Positive:**
  - One command runs the whole product, as on a VPS.
  - The only entry points are two loopback listeners with exact allowlists.
  - The source address cannot be spoofed.
  - Paths the edge and Tomcat would read differently are refused before anything is stored or logged.
  - Operations, the Shell or one service can be replaced alone.
- **Trade-offs accepted:**
  - Networks separate by membership, not by authorization: every container on a network can reach the others on it directly, so the Shell can reach Ingestion's and Delivery's Actuator endpoints. Nothing claims that internal endpoints are unreachable from the Docker host or from other containers.
  - Ingestion stores slightly different headers through the edge than for a direct request (README, "What the edge does"); a header line without a colon is stored instead of refused (TD-47).
  - The body limit is fixed at 1 MiB in the edge; raising Ingestion's own limit has no effect through it.
  - The edge's 15 s stop does not cover a request waiting up to 60 s on a service: that request is cut, and Ingestion may still store it.
  - On Docker Desktop, requests from this machine reach the edge from its network's gateway, which is then the stored source address; other setups were not checked.
- **Risks and follow-ups:**
  - No rate limiting (TD-54).
  - `crit`-only error logs (TD-51).
  - Image digests are updated by hand, and RabbitMQ's tag has since moved (TD-48).
  - The subnet may collide (TD-49).
  - Shared RabbitMQ user (TD-50); shared internal token (TD-11); secrets in environment variables (TD-2).
  - No backend image CI until S14 (TD-53).
  - The stack needs Shell and Operations images built from HookFerry-Frontend's S13 revision or later, and Compose cannot tell which revision an image was built from.
  - Large event details push Delivery near its limit (TD-43).
  - The dashboard listener must stay on loopback until M1-4 (TD-46, TD-45).

## Verification

**Gates:** `./mvnw verify`, `docker compose config --quiet` in three modes, and `nginx -t` in the pinned image.

**Acceptance run:** on 3 Dec 2026, Docker Desktop with Engine 28.3.0 and Compose 2.38.1, in a throwaway project (`hookferry-s13check`) with its own ports, subnet, volumes and generated secrets. The owner's containers, volumes, images and networks were identical before and after. Results:

- **Start:**
  - On new volumes, `up --wait` returned in 61 s; a restart with data took 40 s.
  - From `up -d` on new volumes, the first webhook was accepted after 41 s. Before that the client saw a refused connection, then the edge's 502 while Ingestion started; no 404, so the configuration copy was in place when Ingestion first answered.
- **Exposure:** only the edge's two ports and the development infrastructure, all on `127.0.0.1`. Users: 10001 in the services, 101 in the edge, Shell and Operations, 100 in RabbitMQ.
- **Routing:** 139 automated checks over raw sockets, all passed; the final run, against the committed configuration and with checks from inside the Shell's container added, passed 145 of 145. They cover:
  - methods and `Allow`;
  - 13 non-canonical webhook paths and 11 dashboard paths;
  - absolute and asterisk forms;
  - 29 reserved roots and descendants;
  - 10 bad `Host` values;
  - query strings stored byte for byte;
  - bodies of exactly 1 MiB (accepted intact, by length and chunked) and one byte more (413), and 3 MiB (413, not a reset);
  - header and request-line limits;
  - service Problem Details passed through;
  - security headers on every response, errors included.

  No refused request was stored.
- **Source address:** a spoofed `X-Forwarded-For` and five similar headers were never trusted through the edge, nor `X-Forwarded-For` from the Shell's container.
- **Outages:**
  - With Ingestion or Delivery stopped, the edge answered 502 and recovered without a restart.
  - With Ingestion paused, the edge answered 504 after 60.0 s; that request was still stored once Ingestion resumed (TD-23).
  - With Management or RabbitMQ stopped, webhooks were still accepted and delivered.
- **Logs:** 17 synthetic markers (22 in the final run), sent in query strings, paths, header values, `Authorization`, `Cookie`, `User-Agent` and `Referer` through every kind of request above, and seven secrets appeared 0 times in all nine containers' logs.
- **Shutdown:**
  - Delivery stopped during an 8 s delivery attempt in 8.0 s with exit code 143, and the run ended `SUCCEEDED`.
  - The idle edge stopped in 0.8 s; with a request waiting on a paused Ingestion it was killed after 15 s (exit 137).
  - A full stop ran in dependency order, the edge first and PostgreSQL last, with no kill.
- **Browser** (Chromium, through the edge): list, detail of a 1 MiB event, a deep link reloaded, the remote entry, lazy chunks and both stylesheets. There were 0 console messages, so no CSP violation. With Operations stopped, the Shell showed its fallback, and it recovered once Operations was back.
- **Operations replaced alone:** the Shell's and the edge's containers were unchanged, and the next page load ran the new build. When the new container got a different address, the edge served it within 0.4 s, without a restart.
- **Memory** (`docker stats`, MiB):

  | Point | Edge | Shell, Operations | Ingestion | Delivery | Management | PostgreSQL | RabbitMQ |
  | --- | --- | --- | --- | --- | --- | --- | --- |
  | Idle | 5 | 8 each | 207 | 239 | 178 | 119 | 106 |
  | Steady traffic, 10 per second | 5 | 8 each | 188 | 218 | 167 | 121 | 131 |
  | 1,000 webhooks of 64 KiB, 50 at a time (all 200 in 5.8 s) | 10 | 8 each | 230 | 220 | 167 | 185 | 96 |
  | 60 details of a 1 MiB event, 20 at a time | 5 | 8 each | 233 | 301 | 167 | 220 | 187 |
  | 20 details of an 8 MiB event, 10 at a time | 48 | 8 each | 185 | 455 | 167 | 130 | 114 |
  | After the outages and a restart | 4 | 8 each | 183 | 208 | 164 | 86 | 93 |

  There were no restarts and no OOM kills. The 8 MiB event was stored through a temporary second Ingestion in the throwaway project, because the edge's 1 MiB limit was not changed. The heaviest points came to about 1.1 GiB in all, and 1.25 GiB with the development test destination (about 145 MiB), so a 4 GB VPS has room. The 2.3 GB in the proposal was the sum of the limits, not a measurement.
- **Image sizes** (`docker image inspect`): Management 103 MB, Ingestion 105 MB, Delivery 108 MB, Shell 29 MB, Operations 29 MB. Docker Desktop's `docker image ls` shows 352 to 362 MB and 102 MB, which includes the unpacked layers.

**Not verified here:** Linux hosts and Engine-specific loopback publishing (S14), access from another machine, browsers other than Chromium, and an ARM host (the pinned indexes include `arm64`).
