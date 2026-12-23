-- The endpoint's delivery settings, copied from Management (M2-2), with Management's defaults.

alter table endpoint_replica
    add column max_attempts            smallint not null default 7  check (max_attempts between 1 and 20),
    add column timeout_seconds         smallint not null default 10 check (timeout_seconds between 1 and 30),
    add column max_concurrent_attempts smallint not null default 5  check (max_concurrent_attempts between 1 and 16);

-- Management may have been upgraded first, and its settings changed at a version this replica already holds without
-- them. Version 0 makes the next reconciliation store every endpoint again; nothing else about a row changes.
update endpoint_replica set config_version = 0;
