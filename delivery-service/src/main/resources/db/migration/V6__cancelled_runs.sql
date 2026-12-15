-- M1-5: a run whose endpoint was disabled or deleted, or whose destination changed, before it was sent is CANCELLED
-- with the reason. Only QUEUED runs are cancelled; a run IN_PROGRESS finishes its attempt. Existing rows keep their
-- status and get no reason.

alter table delivery_run drop constraint delivery_run_status_check;
alter table delivery_run add constraint delivery_run_status_check
    check (status in ('QUEUED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED', 'CANCELLED'));

alter table delivery_run add column cancel_reason varchar(24)
    check (cancel_reason in ('ENDPOINT_DISABLED', 'ENDPOINT_DELETED', 'DESTINATION_CHANGED'));
alter table delivery_run add constraint cancel_reason_when_cancelled
    check ((status = 'CANCELLED') = (cancel_reason is not null));
