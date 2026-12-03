ALTER TABLE nd_migration_cutover ADD COLUMN activation_group text
    CHECK (activation_group ~ '^[0-9a-f]{64}$');
