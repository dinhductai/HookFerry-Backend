-- The idempotent consumer (S7): each event.accepted message becomes one event and one INITIAL run, stored in one
-- transaction together with the message's ID, and acknowledged only after the commit. Three unique keys protect
-- against repeats: processed_message for broker messages, event.event_id for events, and one_initial_run_per_event
-- for runs. The dispatcher (S8) records delivery attempts.

create table processed_message (          -- idempotent consumer
    message_id    uuid primary key,         -- Broker Message ID
    message_type  varchar(40) not null,
    processed_at  timestamptz not null default now()
);

create table event (
    event_id       uuid primary key,        -- the same HookFerry Event ID as in Ingestion
    endpoint_id    uuid        not null,    -- no foreign key: the replica may arrive after the event
    received_at    timestamptz not null,
    correlation_id varchar(64) not null,    -- carried over from Ingestion
    source_ip      inet,
    query_string   text,
    headers        jsonb       not null,
    content_type   text,
    body           bytea       not null,
    body_size      integer     not null,
    body_sha256    bytea       not null,
    stored_at      timestamptz not null default now()
);

create table delivery_run (
    run_id           uuid primary key,
    event_id         uuid        not null references event (event_id),
    kind             varchar(24) not null check (kind in ('INITIAL')),  -- REPLAY, PROVIDER_REDELIVERY, SIMULATION, TEST later
    status           varchar(16) not null check (status in ('QUEUED', 'IN_PROGRESS', 'SUCCEEDED', 'FAILED')),
    destination_url  text,                    -- snapshot at creation; null until Delivery has the endpoint
    next_attempt_at  timestamptz not null,
    lease_expires_at timestamptz,
    attempt_count    integer     not null default 0,
    created_at       timestamptz not null,
    finished_at      timestamptz
);
create unique index one_initial_run_per_event on delivery_run (event_id) where kind = 'INITIAL';
create index due_runs on delivery_run (next_attempt_at) where status = 'QUEUED';
create index expired_leases on delivery_run (lease_expires_at) where status = 'IN_PROGRESS';

create table delivery_attempt (
    attempt_id       uuid primary key,       -- Delivery Attempt ID
    run_id           uuid        not null references delivery_run (run_id),
    attempt_number   integer     not null,
    started_at       timestamptz not null,
    finished_at      timestamptz,
    outcome          varchar(24),            -- SUCCEEDED, HTTP_ERROR, TIMEOUT, CONNECTION_ERROR, BLOCKED, INTERRUPTED
    status_code      integer,
    duration_ms      integer,
    response_headers jsonb,
    response_excerpt bytea,                  -- first 16 KB
    error_detail     text,
    unique (run_id, attempt_number)
);
