-- The configuration epoch this replica was built from (M1-5, TD-18): Management's database ID, from its internal API.
-- Another epoch means Management's database was reset or restored and its config versions may have started again,
-- so the reconciler replaces the whole replica instead of comparing versions. Empty until the first answer with one.

create table config_epoch (
    singleton   boolean     primary key default true check (singleton),
    epoch       uuid        not null,
    recorded_at timestamptz not null
);
