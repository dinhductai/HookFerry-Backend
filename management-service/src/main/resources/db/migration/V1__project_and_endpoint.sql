-- Management owns the endpoint configuration. Ingestion and Delivery keep their own copies (S4), fed by the
-- internal API, which sends the ingest token only as its SHA-256 hash.

create table project (
    id          uuid primary key,
    name        varchar(100) not null,
    created_at  timestamptz  not null default now()
);

create table endpoint (
    id              uuid primary key,
    project_id      uuid         not null references project (id),
    name            varchar(100) not null,
    source_type     varchar(16)  not null check (source_type in ('GENERIC')),  -- GITHUB in M2
    status          varchar(16)  not null check (status in ('ACTIVE', 'DISABLED', 'DELETED')),
    ingest_token    varchar(64)  not null unique,  -- shown to the admin; only its SHA-256 leaves Management
    destination_url text         not null,
    config_version  bigint       not null,         -- +1 on every change; deletion keeps a tombstone row
    created_at      timestamptz  not null default now(),
    updated_at      timestamptz  not null default now()
);
