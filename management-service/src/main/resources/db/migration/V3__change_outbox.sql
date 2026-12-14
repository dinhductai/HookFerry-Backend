-- endpoint.changed notifications (M1-5). A row is written in the transaction that changes the endpoint, and deleted
-- once RabbitMQ confirms its message routed. A row never holds a setting or secret: only which endpoint changed, to
-- which version. Rows are retried for as long as it takes; replicas also reconcile every 60 s, so a late message
-- only delays a change.

create table change_outbox (
    message_id       uuid        primary key,                  -- the Broker Message ID, the same on every re-publish
    endpoint_id      uuid        not null,
    config_version   bigint      not null,
    correlation_id   varchar(64) not null,
    occurred_at      timestamptz not null,
    publish_attempts integer     not null default 0,
    next_attempt_at  timestamptz not null,
    last_error       varchar(32)                               -- why the last attempt failed; never broker text
);

create index change_outbox_due on change_outbox (next_attempt_at);
