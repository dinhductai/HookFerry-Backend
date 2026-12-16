# 0013. Masked values are revealed per event through a POST, and destinations are write-only

- **Status:** Proposed
- **Date:** 2026-12-16
- **Deciders:** project owner
- **Related:** M1-7 (proposal G1–G7, Q1–Q6 approved 2026-12-16), PRD FR-50, FR-51, FR-52, NFR-12, NFR-14, AC-17 and AC-18, HookFerry-Backend #37, ADR 0007, ADR 0009

## Context

Since S9, Delivery's query API masks sensitive header and query values by name (`Bearer ***`, `***`). Before M1-7, nothing could show them again: an operator debugging a signature or a token mismatch could not see what was received. FR-50 asks for masked values that can be revealed explicitly. FR-51 asks for destinations that are never shown in full after saving, because a destination's path or query can hold a credential: Slack's webhook path, or a `?key=` parameter.

Delivery and Management answer the dashboard through the BFF (ADR 0007), which holds the operator's session and checks the CSRF token on every method but GET and HEAD (ADR 0009). The browser keeps API answers in TanStack Query's cache while a screen is open.

## Decision

**Reveal.** Delivery answers `POST /api/delivery/events/{eventId}/reveal` with the values its detail masks, exactly as stored:

- the request's header lines and query string;
- the response header lines of each attempt that received one.

Bodies and response excerpts are never masked, so they are not part of the answer.

- **Who may reveal:** the same rule as the detail, the operator's token with the role `hookferry-admin`.
- **Audit:** each reveal logs one line, with the event ID, the operator's subject and the correlation ID, never a value.
- **Why a POST:** it is never prefetched, cached or bookmarked, and the BFF checks the CSRF token before relaying it.
- **In the browser:** the Operations app keeps the answer in the screen's state only, never in the query cache, storage or the URL. Hide, or leaving the event, drops it.
- **Listed headers:** `HOOKFERRY_MASKED_HEADERS`, a deployment setting, lists more header names to mask besides the built-in ones. They are revealed the same way.

**Write-only destinations.** Management's admin API never answers `destinationUrl` once it is saved. It answers instead:

- `destinationHost`: the host, with a port that is not the scheme's default;
- `destination`: a display form, the scheme and that host followed by `/…` when the URL has a path, a query or a fragment.

A change sends a whole new `destinationUrl`. The Management app shows the display form, and its "Change destination" field starts empty.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Reveal one header line at a time | Finer grained; reveals only what is needed | A call per line; needs line identities the API does not have; little gain with one operator | One reveal per event (Q1) |
| Reveal with a GET, or a `?reveal=true` on the detail | Simpler | Can be prefetched, cached or logged as a URL; the BFF does not check CSRF on GET | A POST |
| Answer the destination with its query values masked by the webhook rules | Shows more of the URL | Misses credentials in the path (Slack) or under innocent names | Write-only with the host (Q3) |
| Keep the full destination, with a reveal | Easy to check what was saved | FR-51 says never shown in full after saving | Breaks the requirement |
| Listed headers as a setting in the UI | Changeable without a restart | Needs a settings page, storage and propagation | An environment variable now (Q2), like the private-destination setting (ADR 0012) |

## Consequences

- **Positive:**
  - The operator can see what was received when debugging, and only on an explicit, logged action.
  - Masked values never reach the browser's cache.
  - A destination's credentials no longer leave Management after saving, in any answer or screen.
  - The stack check's privacy phase checks the answers, logs, frontend files and database dumps for the run's markers (AC-17).
- **Trade-offs accepted:**
  - The audit trail is a log line, not stored history. A stored audit comes with M3.
  - An operator who needs to see a saved destination must look it up where it was copied from, or replace it.
  - Changing `HOOKFERRY_MASKED_HEADERS` needs a restart of Delivery.
  - Masking stays a heuristic by name: a secret under an innocent header name is not masked, and so needs no reveal.
- **Risks and follow-ups:**
  - Ingest tokens, destinations and webhook header values are still stored in plain text until M1-8 (NFR-12, TD-73).
  - Revealed values are on screen until Hide: a shoulder-surfing risk the operator controls.

## Verification

- **Delivery integration tests:**
  - the reveal answers every stored value unmasked, with `no-store`;
  - it logs who asked and no value;
  - 400, 404 and 405 answers, and the OpenAPI document;
  - a listed header is masked in the detail.
- **Security tests:** 401 and 403 for the reveal in Delivery; the BFF refuses it without the CSRF token and relays no body.
- **Management integration tests:** the new answer shape; a PATCH is never echoed back.
- **Frontend tests:** Reveal and Hide; values kept out of the cache, storage and the URL; markup in every shown value stays text.
- **The stack check's privacy phase (V1–V7):** run locally and in CI.
