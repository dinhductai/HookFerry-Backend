-- Ingestion's copy of what it needs from each endpoint's configuration, kept by the reconciler (S4) from
-- Management's internal API. Rows are never deleted: a deleted endpoint stays as a DELETED tombstone. A row changes
-- only when Management sends a strictly higher config_version.

create table endpoint_replica (
    endpoint_id         uuid primary key,
    ingest_token_sha256 bytea       not null unique,  -- SHA-256 of the ingest token's UTF-8 bytes, never the token
    source_type         varchar(16) not null,
    status              varchar(16) not null,
    config_version      bigint      not null,
    synced_at           timestamptz not null          -- when this config_version was applied
);
