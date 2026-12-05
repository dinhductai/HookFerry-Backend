# 0007. Route the dashboard's API through a Spring MVC BFF that relays Delivery's two query routes

- **Status:** Accepted on 2026-12-05, after the owner's review of M1-1 (PR #19, merged as `7ba5f09`).
- **Date:** 2026-12-05
- **Deciders:** project owner
- **Related:** M1-1; [ADR 0005](0005-containers-and-the-nginx-edge.md), whose dashboard routing and networks this changes; TD-45, TD-46; M1-3 (login and sessions) and M1-4 (authorization) build on it

## Context

Until M1-1 the edge sent Delivery's two query routes, `GET` and `HEAD` on `/api/delivery/events` and `/api/delivery/events/{eventId}`, straight to Delivery, which was on the edge network for that (ADR 0005). The plan puts a backend for frontend (BFF) between the dashboard and the services: M1-3 adds login and server-side sessions there, and M1-4 relays the user's token to the services, which then check the role `hookferry-admin`. M1-1 only builds the BFF's place in the stack, so those steps change one service instead of the edge's routing. It must:
- add no authentication yet, and expose nothing that is not exposed today;
- pass Delivery's answers through as they are, bodies of up to about 12 MiB included (TD-43), without holding them whole;
- answer clearly when Delivery is down or slow, and keep webhook data out of its logs (TD-14, TD-26).

Facts checked while building it, on 4 and 5 Dec 2026, each covered by a test:
- Spring Framework 7.1's `JdkClientHttpRequestFactory` asks for gzip by default and unpacks the body, dropping `Content-Length`; the relay turns that off and passes Delivery's body on as sent.
- Its read timeout bounds the whole exchange, the body included: Spring closes the body when it expires. A body that stalls after the status line is cut at the deadline, like one that breaks off.
- When the client goes away, Spring would read the rest of Delivery's answer before closing the exchange; the relay closes Delivery's body instead.
- Once the status line is sent on, a failure can no longer be answered: only a closed connection tells the client the body is incomplete.
- Tomcat refuses an encoded slash or NUL in the path with 400 before any filter runs.
- Nginx answers a request for a `proxy_pass` prefix location without its trailing slash (`/api` for `location ^~ /api/`) with its own HTML 301 to `/api/`. The first stack run caught it; an exact `location = /api` returns the edge's 404 instead, as `/apps/operations` already did.

## Decision

A new `bff-service` module, Spring MVC on Tomcat with Spring's `RestClient` over the JDK `HttpClient`, relays exactly two routes to Delivery's query API; the edge sends every `/api/` path on the dashboard listener to it, and Delivery leaves the edge network.

**Routes.** `GET` and `HEAD` on `/api/delivery/events` and `/api/delivery/events/{eventId}`, the event ID being letters, digits and hyphens. Delivery's URL is built from the route, never from the path the client sent. Any other path gets 404, any other method 405, and a query string that is not percent-encoded 400 `invalid-query-string`, all without reaching Delivery.

**Headers.** Delivery gets the client's `Accept`, the list's query string unchanged and the correlation ID; cookies, `Authorization`, `Forwarded`, `X-Forwarded-*`, hop-by-hop and every other header stay behind. The client gets Delivery's status, `Content-Type`, `Content-Length` and body, plus the BFF's `X-Correlation-ID` and `Cache-Control: no-store`. Delivery's errors pass through unchanged.

**Streaming and failures.** The status and headers are sent on as soon as they arrive, then the body in 8 KiB blocks, each flushed. Connecting may take 2 s, and the whole answer 30 s, under the edge's 60 s between two reads. Before Delivery's status line: 502 `upstream-unavailable` when it cannot be reached, 504 `upstream-timeout` when it is too slow, both Problem Details with a correlation ID. After it: a body that breaks off closes the client's connection; a client that goes away closes Delivery's.

**Logs.** One JSON line per relayed request: the route's name, the method, the status, the duration, the outcome (`completed`, `client-gone`, `broken-off`, `unavailable`, `timeout`) and the correlation ID, and a failure's class without its message. Never the path, query string, headers or body.

**Containers.** The image follows the services' Dockerfile pattern (user 10001, read-only root, no capabilities, 512 MiB). The BFF is on the `default` and `edge` networks; Delivery on `default` only, so neither the edge nor the Shell nor Operations can reach it. The edge keeps its `Host`, path and method checks before `/api/`, labels it `api` in its access log, and starts after the BFF. The BFF does not wait for Delivery. It publishes no port; runs from the IDE use `127.0.0.1:8094`, with Delivery at `127.0.0.1:8093`.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Keep the edge routing to Delivery (ADR 0005) | Nothing to build | No place for M1-3's sessions and M1-4's token relay; Delivery stays on the edge network | Every later step would change the edge's routing again |
| Spring Cloud Gateway (WebFlux or Server MVC) | Routing, filters and token relay built in | A new framework and dependency for two routes; Spring Cloud is approved only from M1-11 | Too much for two routes; can be revisited if the BFF grows many |
| The BFF forwards any `/api/delivery/**` path | Delivery's next routes need no BFF change | The BFF would expose whatever Delivery adds, unreviewed | The edge's exact-allowlist rule moves into the BFF instead |
| WebClient, or Apache HttpClient 5 | Non-blocking client; richer connection control | A new dependency (Reactor Netty or HttpClient 5) | The JDK client is already there, and a blocking relay on Tomcat's threads is enough for one operator |
| Buffer Delivery's answer, then send it | A failure could always become a 502 | Memory up to the largest detail per request (TD-43) | Streaming keeps memory flat; a cut connection is the honest answer |

## Consequences

- **Positive:**
  - Delivery's query API is reachable from the dashboard only through the BFF, which knows its two routes; Delivery is off the edge network.
  - M1-3 and M1-4 can add sessions and token relay in one service without changing the edge's routing.
  - The BFF's 502 and 504 carry a correlation ID, so they can be told from the edge's own.
- **Trade-offs accepted:**
  - One more JVM (512 MiB) and one more hop for every dashboard API call.
  - The BFF has no authentication until M1-4 (TD-45): anything that reaches it reads every stored webhook, as Delivery's API did. The dashboard listener stays on loopback (TD-46).
  - Networks still separate by membership only: the BFF, on the `default` network, can reach PostgreSQL, RabbitMQ and Management, with no credentials for them (TD-58).
  - Each new Delivery route needs a BFF change and a test.
  - `OPTIONS` gets 200 with the allowed methods from the BFF, but the edge refuses it with 405 first (TD-59).
  - The 30 s response timeout bounds the whole answer, body included, so a client too slow to read a large detail within it is cut off (TD-61). A timeout between reads would not cut it, but would let a Delivery that trickles its body hold a BFF thread without limit.
  - The frontend's development servers still send `/api/delivery` straight to Delivery, not through the BFF (TD-57).
- **Risks and follow-ups:**
  - After Delivery is recreated at another address, the BFF keeps trying the old one, answering 504 after its 2 s connect timeout, until the JVM looks the name up again. The BFF leaves the JDK's default cache of a lookup, 30 s, unchanged. Measured in two stack runs (D8): the BFF relayed again 25.6 s and 24.9 s after the recreation began, 9.5 s and 12.8 s after the new Delivery first answered at its new address. A shorter cache for the BFF (`networkaddress.cache.ttl`) would bring it closer to the edge's 5 s.
  - Delivery logs no line for a query it answers, so a query's correlation ID shows in the edge's and the BFF's logs only (TD-60).
  - A connection cut after the status line is the only sign of a broken body; the client must treat it as a failure.

## Verification

- `./mvnw verify`: the BFF's tests stand a WireMock, or a scripted socket server, in for Delivery. They check the headers sent and returned, the paths and methods refused, query strings, 502 for refused and broken connections, 504 for a slow answer, a body passed on while Delivery still holds part of it back, a body that breaks off, a body that stalls past the response timeout, and a client that goes away.
- `python deploy/verify/verify_stack.py run`: both routes through the edge and the BFF, with one correlation ID in the edge's and the BFF's logs (T2); every other `/api/` path gets the BFF's 404 and every other method the edge's 405 (E5); the edge cannot resolve `delivery-service`, and neither the edge nor the Shell gets a TCP connection to Delivery's address, which the BFF reaches (E7); with Delivery stopped, the BFF answers 502 or 504 with its correlation ID (D3); with Delivery recreated at another address, the BFF reaches it again without a restart, and the run records how long that took (D8).
- Operations, in a browser, lists events and shows one through the BFF.
- **Rollback:** route `/api/` back to `http://delivery-service:8080` in `edge.conf` (the two exact locations of ADR 0005), and put Delivery back on the edge network.
