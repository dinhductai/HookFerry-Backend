-- How Delivery sends an endpoint's webhooks (M2-2). The defaults are what every endpoint did before; Delivery's replica
-- has the same ones, so no config_version is raised.

alter table endpoint
    add column max_attempts            smallint not null default 7  check (max_attempts between 1 and 20),
    add column timeout_seconds         smallint not null default 10 check (timeout_seconds between 1 and 30),
    add column max_concurrent_attempts smallint not null default 5  check (max_concurrent_attempts between 1 and 16);
