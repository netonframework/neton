ALTER TABLE nd_async_inbox ADD COLUMN canonical_message_id text,
    ADD FOREIGN KEY (namespace,tenant,source_id,target_id,canonical_message_id)
        REFERENCES nd_async_inbox(namespace,tenant,source_id,target_id,message_id),
    ADD CHECK (canonical_message_id IS NULL OR (canonical_message_id <> message_id
        AND payload = '' AND result IS NULL AND rejection IS NULL AND owner_token IS NULL));

CREATE UNIQUE INDEX nd_async_inbox_canonical_invocation
    ON nd_async_inbox(namespace,tenant,source_id,target_id,invocation_id) WHERE canonical_message_id IS NULL;

DO $$
DECLARE old_constraint name;
BEGIN
    SELECT conname INTO STRICT old_constraint FROM pg_constraint
    WHERE conrelid = 'nd_async_inbox'::regclass AND contype = 'u'
      AND pg_get_constraintdef(oid) = 'UNIQUE (namespace, tenant, source_id, target_id, invocation_id)';
    EXECUTE format('ALTER TABLE nd_async_inbox DROP CONSTRAINT %I', old_constraint);
END $$;

DROP INDEX nd_async_inbox_ready;
CREATE INDEX nd_async_inbox_ready ON nd_async_inbox(namespace,tenant,source_id,target_id,received_at,message_id)
    WHERE canonical_message_id IS NULL AND result IS NULL AND rejection IS NULL;
