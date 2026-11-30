# 0004. Dispatch runs with leases fenced by the attempt number, and no transaction during HTTP

- **Status:** Accepted on 2026-11-30, with the owner's review of S8 (PR #11). It records the S8 decisions the owner approved on 2026-11-30, and the outcome rules S8 had to define.
- **Date:** 2026-11-30
- **Deciders:** project owner
- **Related:** S8 (implementation plan), PR #11, K3 and M1-6, ADR 0003, TD-37 to TD-40

## Context

Delivery must send each queued run to a destination it does not control, record every attempt, and survive a crash mid-request. The architecture rules say Delivery never holds a transaction or lock during an HTTP call, recovers interrupted runs through leases, and runs one dispatcher in V1. A request can take up to its 10 s deadline; a crash, a stop or a lost database connection can happen at any point between claiming a run and recording its outcome.

## Decision

Each attempt is three steps, and only the first and last touch the database, each in one short transaction:

1. **Claim:** lock the earliest due `QUEUED` run with `FOR UPDATE SKIP LOCKED`, mark it `IN_PROGRESS` with a lease of 60 s, increment `attempt_count`, insert the attempt row, commit.
2. **Send** with Java's `HttpClient`, with no transaction, connection or lock held.
3. **Record** the attempt and the run together, with `where status = 'IN_PROGRESS' and attempt_count = :attempt`. Zero rows means the attempt was recovered meanwhile: the result is discarded.

Lease recovery runs on its own thread every 15 s. It locks expired `IN_PROGRESS` runs with `SKIP LOCKED`, marks their unfinished attempt `INTERRUPTED` and queues them again, fenced the same way. All times come from the service's clock.

Outcome rules:

- A response status decides the outcome once it has arrived, even if reading the excerpt fails afterwards.
- `BLOCKED` covers every refusal before network activity: a destination not allowed, and a request the client cannot send unchanged.
- An unclassified failure while sending finishes the run, so that it never cycles through recovery.

## Alternatives considered

| Option | Pros | Cons | Why not chosen |
| --- | --- | --- | --- |
| Hold the row lock or a transaction during the request | No lease and no recovery job | A slow destination holds a connection and a lock for up to 10 s per worker; a crash rolls back the attempt row, so the attempt is lost from the history | Breaks the architecture rule; hides attempts |
| Fence by the lease timestamp (`lease_expires_at = :lease`) | Also detects a stale worker | Ties correctness to timestamp equality across Java and PostgreSQL precision | The attempt number is an integer already counted by the claim, and identifies the attempt as well |
| Database time (`now()`) for leases | Survives clock differences between several Delivery instances | S7 already dates runs with the service's clock, and tests could no longer move time | V1 runs one Delivery per database; one clock for creation, claim, expiry and recovery is consistent |
| Advisory locks or a separate leader for recovery | Explicit ownership | More moving parts for one instance | `SKIP LOCKED` and the fence already make concurrent recoveries and recordings safe |
| Outcome from the body: a body that breaks after the status is a `CONNECTION_ERROR` | Treats a partial response as failed | The destination already answered; retrying a request it accepted would send it twice | The status is the destination's answer; the excerpt and `error_detail` show the body problem |
| Drop a header the JDK client cannot send unchanged, and send the rest | The webhook is delivered | The destination receives a changed request, silently | A refused attempt with `UNSENDABLE_HEADER` is visible; a changed one is not (TD-39) |

## Consequences

- **Positive:** no lock or transaction during HTTP; every attempt is in the history, the interrupted ones included; a worker can never overwrite a newer attempt or a recovery; recovery works while every worker is busy.
- **Trade-offs accepted:** delivery is at-least-once. A request the destination processed before a crash, or before a lost recording, is sent again as the next attempt. Cancelling a timed-out exchange cannot undo what the destination already received.
- **Risks and follow-ups:** recovery has no cap (TD-37), and runs without a destination wait without end (TD-38); both are for M2's retry policies. Several Delivery instances would need synchronised clocks or database time. The allow-list compares names only until M1-6 (TD-40).

## Verification

- Store tests against PostgreSQL: claim rollback, concurrent claims, stale workers after a recovery and after a newer attempt, recovery racing a recording in both orders, concurrent recoveries, batches.
- Dispatcher tests with WireMock: no connection, transaction or lock is held while a request is in flight, and the run's row can be updated meanwhile; a stop that interrupts a request leads to attempt 2 after the restart.
- The S8 acceptance check kills Delivery mid-request on a disposable Compose stack.
