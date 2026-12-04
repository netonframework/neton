ALTER TABLE ns_compensation_recovery ADD COLUMN outcome text NOT NULL DEFAULT 'RESUMED'
    CHECK (outcome IN ('RESUMED', 'CONFLICT'));
