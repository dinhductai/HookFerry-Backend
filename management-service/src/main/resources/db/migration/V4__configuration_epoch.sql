-- The configuration epoch (M1-5, TD-18): one random ID, created with this database. The internal API sends it with
-- every answer. A replica that sees another epoch knows Management's database was reset or restored, so config
-- versions may have started again, and it replaces its whole copy instead of comparing versions.

create table configuration_epoch (
    singleton  boolean     primary key default true check (singleton),
    epoch      uuid        not null,
    created_at timestamptz not null default now()
);

insert into configuration_epoch (epoch) values (gen_random_uuid());
