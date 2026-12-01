ALTER TABLE nd_migration_cutover ADD COLUMN outbox_managed boolean NOT NULL DEFAULT false;
ALTER TABLE nd_migration_retirement ADD COLUMN outbox_manifest text CHECK (outbox_manifest ~ '^[0-9a-f]{64}$');
