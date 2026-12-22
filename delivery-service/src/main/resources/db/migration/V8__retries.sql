-- Automatic retries (M2-1, ADR 0015). A failed attempt worth repeating queues its run again with a later
-- next_attempt_at; a run whose allowed attempts are used up ends EXHAUSTED.

alter table delivery_run drop constraint delivery_run_status_check;
alter table delivery_run add constraint delivery_run_status_check
    check (status in ('QUEUED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'EXHAUSTED', 'CANCELLED'));

-- ENDPOINT_UNKNOWN: Delivery never learned of the run's endpoint (TD-38).
alter table delivery_run drop constraint delivery_run_cancel_reason_check;
alter table delivery_run add constraint delivery_run_cancel_reason_check
    check (cancel_reason in ('ENDPOINT_DISABLED', 'ENDPOINT_DELETED', 'DESTINATION_CHANGED', 'ENDPOINT_UNKNOWN'));

-- Attempts cut off before their outcome was stored. They use up none of the allowed attempts, but have a cap of their
-- own (TD-37).
alter table delivery_run add column interrupted_count integer not null default 0;
update delivery_run r
set interrupted_count = (select count(*) from delivery_attempt a
                         where a.run_id = r.run_id and a.outcome = 'INTERRUPTED')
where r.status in ('QUEUED', 'IN_PROGRESS') and r.attempt_count > 0;
