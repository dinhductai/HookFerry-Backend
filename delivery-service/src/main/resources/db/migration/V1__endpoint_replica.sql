-- Delivery's copy of what it needs from each endpoint's configuration, kept by the reconciler (S4) from
-- Management's internal API. Rows are never deleted: a deleted endpoint stays as a DELETED tombstone. A row changes
-- only when Management sends a strictly higher config_version.

create table endpoint_replica (
    endpoint_id     uuid primary key,
    project_id      uuid         not null,
    name            varchar(100) not null,
    status          varchar(16)  not null,
    destination_url text         not null,  -- may hold credentials: never logged
    config_version  bigint       not null,
    synced_at       timestamptz  not null   -- when this config_version was applied
);
