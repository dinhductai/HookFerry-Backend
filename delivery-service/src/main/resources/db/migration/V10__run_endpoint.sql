-- Each run also stores its event's endpoint (M2-2, ADR 0016), so that taking the next run finds each endpoint's earliest
-- waiting run in an index, however many wait.

alter table delivery_run add column endpoint_id uuid;
update delivery_run r set endpoint_id = e.endpoint_id from event e where e.event_id = r.event_id;
alter table delivery_run alter column endpoint_id set not null;

create index waiting_runs_of_endpoint on delivery_run (endpoint_id, next_attempt_at) where status = 'QUEUED';
drop index due_runs;
