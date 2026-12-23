# 0016. One claim at a time keeps each endpoint's limit

- **Status:** Proposed
- **Date:** 2026-12-23
- **Deciders:** project owner
- **Related:** M2-2 (proposal, Q1 and Q2 approved 2026-12-23), PRD FR-24, FR-26, FR-27 and AC-9, ADR 0004, ADR 0015

## Context

An endpoint sets how many of its webhooks may be sent at the same moment. A destination must never see more, also after a crash, and an endpoint at its limit must not delay the others, however many of its runs wait.

## Decision

**The database counts.** An endpoint's places are its runs that are `IN_PROGRESS`. The claim takes the earliest due run among the endpoints with a free place.

**Claims take turns** under a PostgreSQL advisory lock that ends with the claim's transaction. Two claims at once could both count the same last free place. The lock is never held while a webhook is sent.

**A crash frees no place early.** An interrupted run stays `IN_PROGRESS` until its lease ends, because the destination may still be working on it.

**Each run stores its endpoint**, with an index on the endpoint and the due time of waiting runs. The claim steps through that index from endpoint to endpoint and reads one run of each, so its cost grows with the endpoints that have waiting runs, not with the runs. Runs whose endpoint Delivery does not know yet are found the same way.

**Finding and locking are two statements.** In one statement, PostgreSQL without fresh statistics chose to read every waiting run.

**The number of attempts and the timeout come from the endpoint** too: the timeout when an attempt starts, the number when it ends. A change therefore reaches runs that already wait, and cancels none. The waits between attempts stay one setting for the installation; the last one repeats, and no attempt starts more than 72 h after the first.

## Alternatives considered

- **A counter in memory:** lost in a crash, when the destination may still be working on the interrupted requests.
- **A counter column per endpoint:** a second place for the same fact, which every way a run can end would have to keep right.
- **A lock per endpoint:** claims of different endpoints would not wait for each other, but a claim must first find an endpoint, and would have to try several.
- **A queue per endpoint in RabbitMQ:** the state of a run would live in two places (ADR 0015).

## Consequences

- **Positive:** the limit holds across restarts, and one slow destination no longer stops the others.
- **Negative:** claims are a bottleneck of one short transaction per attempt. The M4 benchmark measures it.
- **Negative:** four endpoints at the default limit whose destinations all time out can still fill all 16 workers. Lower limits help.
- **Risks and follow-ups:** after a timeout HookFerry closes the connection and counts the place as free, but the destination may still be working on that request.
