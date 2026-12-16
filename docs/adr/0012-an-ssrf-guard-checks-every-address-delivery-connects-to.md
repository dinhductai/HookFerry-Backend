# 0012. An SSRF guard checks every address Delivery connects to

- **Status:** Proposed
- **Date:** 2026-12-16
- **Deciders:** project owner
- **Related:** M1-6 (proposal G1–G12 approved 2026-12-16), PRD FR-9, NFR-13 and AC-15, architecture B17 and K3, TD-40, ADR 0004

## Context

A destination URL is chosen by whoever configures an endpoint, and Delivery POSTs to it from inside the installation's network. Without a check, a destination can reach Delivery's own loopback, the Docker network (PostgreSQL, RabbitMQ, Keycloak, the services), the host machine or a cloud metadata service at `169.254.169.254`.

The skeleton's allow-list compared host *names* (TD-40): a listed name connected to whatever DNS answered. Checking a resolved address and then letting the HTTP client resolve the name again is not enough either: the answer can change between the two lookups (DNS rebinding).

The JDK `HttpClient` that Delivery used since S8 has no hook for the addresses it connects to. Apache HttpClient 5, approved as K3, takes every address from a `DnsResolver`.

## Decision

Delivery sends with Apache HttpClient 5 (5.6.5, from Spring Boot's dependency management), and its `DnsResolver` is the guard. The guard resolves the host, IP literals included, and checks every address against one explicit table. If any address is not allowed, it refuses the whole host. Otherwise it gives the client the checked addresses, and only those.

- **Always blocked:**
  - unspecified addresses;
  - cloud metadata (`169.254.169.254`, `fd00:ec2::254`);
  - multicast, broadcast and `240/4`;
  - documentation and benchmarking ranges;
  - `100::/64`, Teredo, and IPv4-compatible IPv6.
- **Private:** loopback, RFC 1918, `100.64/10`, `fc00::/7`, link-local. These are blocked unless `HOOKFERRY_ALLOW_PRIVATE_DESTINATIONS=true`, a deployment setting that is off by default.
- IPv4-mapped, NAT64 and 6to4 addresses are judged by the IPv4 address inside them.
- A refusal ends the attempt as `BLOCKED` `DESTINATION_BLOCKED` before any connection. A host without an address ends as `CONNECTION_ERROR` `DNS_FAILED`.
- The allow-list stays as an optional extra restriction, empty by default, and doubles as the plan's rollback mode.
- The client otherwise keeps the S8 rules: HTTP/1.1, no proxy, no redirect, no retry, no cookies or authentication, TLS verification on, one deadline for the exchange. The exchange runs on its own virtual thread, so a slow DNS lookup cannot hold the worker past the deadline.
- Management checks the same table when a destination is saved or changed, so a mistake is answered at once with 400, but the attempt-time check is the one that counts: a name can resolve elsewhere later. A name that does not resolve at save time is saved. The lookup runs before Management's transaction.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Check the resolved addresses, then let the JDK client connect by name | No new dependency | The client resolves again: a rebinding answer reaches the private address | Not safe |
| JDK client to an IP literal URL, with `Host` set by hand | No new dependency | The JDK refuses to set `Host`. TLS would check the certificate against the IP, unless SNI and host name verification were rebuilt by hand | Fragile, and it weakens TLS |
| Filter out the blocked addresses and connect to the rest | A host with one bad record still works | An attacker mixes a public and a private record and relies on fallback or retries | Refusing the whole host is simpler to reason about |
| An outbound proxy (such as Smokescreen) | Enforced outside the JVM | A new container and component for one operator | Not proportionate in V1 |
| The private setting as an instance setting in Management's database | Changeable from the UI | Needs the settings page and propagation; demo mode is M4 | Deferred: an environment variable now |

## Consequences

- **Positive:**
  - The address that is checked is the address the request reaches.
  - Every AC-15 address is blocked by default.
  - The JVM's DNS cache cannot weaken the check.
  - A slow lookup no longer holds a worker.
- **Trade-offs accepted:**
  - The table is kept in two services, Delivery and Management, with the same test cases, because services share no code.
  - A pooled connection may be reused for up to 60 s after its check.
  - A failed TLS handshake on one address makes the client try the next one, and the attempt reports the last failure.
  - The client adds `Connection: keep-alive` and its own `User-Agent` (TD-39).
  - Changing the private setting needs a restart.
- **Risks and follow-ups:**
  - A lookup that hangs keeps its virtual thread until the system resolver gives up, but never the worker.
  - Demo mode, which must never allow private destinations, arrives in M4.

## Verification

- Unit tests of the table (every AC-15 address, boundaries, embedded IPv4 forms) and of the guard (mixed answers, an answer that turns private, literals, no unresolved address handed to the socket).
- Sender integration tests against WireMock: nothing the guard refuses reaches it, and an allowed name reaches the checked address with its own `Host`.
- The stack check's SSRF phase (M1-6, second pull request) runs AC-15 against the real services.
