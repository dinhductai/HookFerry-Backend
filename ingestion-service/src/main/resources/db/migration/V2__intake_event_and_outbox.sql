-- Durable acceptance (S5): a webhook is answered 200 only after its intake_event and its PENDING outbox_message
-- commit in one transaction. The outbox relay (S6) publishes the messages.
--
-- headers: Tomcat hands headers over grouped by name, in the order each name first arrived, with every value of a
-- name in arrival order. Interleaved names (A, B, A) are therefore stored as A, A, B; see README.md.

create table intake_event (
    event_id       uuid primary key,          -- HookFerry Event ID
    endpoint_id    uuid        not null,
    received_at    timestamptz not null,
    correlation_id varchar(64) not null,      -- from X-Correlation-ID if valid, otherwise generated
    source_ip      inet,
    query_string   text,                      -- stored for inspection, never forwarded
    headers        jsonb       not null,      -- [[name, value], ...] in arrival order, duplicates kept
    content_type   text,
    body           bytea,                     -- purged 24 h after dispatch (M2 cleanup)
    body_size      integer     not null,
    body_sha256    bytea       not null
);

create table outbox_message (
    message_id       uuid primary key,        -- Broker Message ID, reused on every re-publish
    event_id         uuid        not null references intake_event (event_id),
    message_type     varchar(40) not null,    -- 'event.accepted'
    traceparent      varchar(55),             -- W3C trace context captured at acceptance
    status           varchar(16) not null check (status in ('PENDING', 'DISPATCHED')),
    publish_attempts integer     not null default 0,
    next_attempt_at  timestamptz not null,
    last_error       text,                    -- NACKED, RETURNED or TIMEOUT
    created_at       timestamptz not null,
    dispatched_at    timestamptz
);
create index outbox_pending on outbox_message (next_attempt_at) where status = 'PENDING';
