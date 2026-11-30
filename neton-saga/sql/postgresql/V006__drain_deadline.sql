ALTER TABLE ns_compensation_drain ADD COLUMN deadline timestamptz NOT NULL
    DEFAULT (clock_timestamp() + interval '30 seconds');
