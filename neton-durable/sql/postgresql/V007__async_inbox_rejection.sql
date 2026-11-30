ALTER TABLE nd_async_inbox
    ADD COLUMN rejection text CHECK (rejection ~ '^[A-Z][A-Z0-9_]{0,63}$'),
    ADD COLUMN owner_token uuid,
    ADD COLUMN owner_until timestamptz,
    ADD CONSTRAINT nd_async_inbox_single_outcome CHECK (result IS NULL OR rejection IS NULL),
    ADD CONSTRAINT nd_async_inbox_lease_pair CHECK ((owner_token IS NULL) = (owner_until IS NULL)),
    ADD CONSTRAINT nd_async_inbox_terminal_unowned CHECK ((result IS NULL AND rejection IS NULL) OR owner_token IS NULL);

DROP INDEX nd_async_inbox_ready;
CREATE INDEX nd_async_inbox_ready ON nd_async_inbox(namespace,tenant,source_id,target_id,received_at,message_id)
    WHERE result IS NULL AND rejection IS NULL;
