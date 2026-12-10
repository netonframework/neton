ALTER TABLE ns_serial_saga_intent ADD COLUMN conflicting_result_seen boolean NOT NULL DEFAULT false;

ALTER TABLE ns_serial_saga_intent ADD CONSTRAINT ns_serial_saga_conflict_requires_result
    CHECK (NOT conflicting_result_seen OR result_json IS NOT NULL);
