ALTER TABLE ns_serial_saga_intent ADD COLUMN drain_result_json text,
    ADD CONSTRAINT ns_serial_saga_drain_result CHECK (
        drain_result_json IS NULL OR (attempt > 0 AND NOT abandoned AND result_json IS NULL
            AND octet_length(drain_result_json) BETWEEN 1 AND 16384)
    );
