-- The admin API (M1-5) changes projects too. Each write names the version it read (If-Match), so two tabs cannot
-- overwrite each other silently. A deleted project stays as a row, hidden from the API, because its endpoints stay
-- as tombstones that point to it.

alter table project
    add column version    bigint      not null default 1,
    add column deleted    boolean     not null default false,
    add column updated_at timestamptz not null default now();
