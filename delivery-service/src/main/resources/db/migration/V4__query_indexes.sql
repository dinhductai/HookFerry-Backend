-- The Delivery query API (S9) lists events newest first, the event ID breaking ties, and reads each event's runs
-- newest first, the run ID breaking ties. Both orders come straight from these indexes: the list reads only the rows
-- it returns, and finding an event's latest run reads one index entry. The latest attempt of a run already comes from
-- the unique key on (run_id, attempt_number).
--
-- Only indexes: no column, constraint or row changes. A plain CREATE INDEX blocks writes to its table while it builds,
-- which takes moments on a skeleton's tables.

create index event_newest_first on event (received_at desc, event_id desc);

create index runs_of_event_newest_first on delivery_run (event_id, created_at desc, run_id desc);
