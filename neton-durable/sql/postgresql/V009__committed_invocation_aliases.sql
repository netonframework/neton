ALTER TABLE nd_dc03_inbox ADD COLUMN is_alias boolean CHECK (is_alias IS NULL OR is_alias);

CREATE UNIQUE INDEX nd_dc03_inbox_canonical_invocation
    ON nd_dc03_inbox(namespace, tenant, source_id, target_id, invocation_id)
    WHERE is_alias IS NULL;

-- V001 let PostgreSQL choose the constraint name. Match its exact key, not its truncated name.
DO $$
DECLARE old_constraint name;
BEGIN
    SELECT conname INTO STRICT old_constraint FROM pg_constraint
    WHERE conrelid = 'nd_dc03_inbox'::regclass AND contype = 'u'
      AND pg_get_constraintdef(oid) = 'UNIQUE (namespace, tenant, source_id, target_id, invocation_id)';
    EXECUTE format('ALTER TABLE nd_dc03_inbox DROP CONSTRAINT %I', old_constraint);
END $$;
