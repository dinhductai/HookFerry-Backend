-- S7 review: each processed message ID records the event it carried, so a known message ID that arrives with another
-- event is refused as an identity conflict.
--
-- Rows written before this migration keep a null event_id: their association was never recorded, and it is never
-- guessed or filled in later from incoming messages. The check is NOT VALID, so it neither scans nor rejects those
-- rows, but every row inserted from now on must carry an event_id. Adding a nullable column without a default and a
-- NOT VALID check rewrites no table data.

alter table processed_message add column event_id uuid;

alter table processed_message
    add constraint processed_message_event_id_required
    check (event_id is not null) not valid;
