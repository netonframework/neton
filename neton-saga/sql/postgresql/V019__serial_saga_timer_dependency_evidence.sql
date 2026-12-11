ALTER TABLE ns_serial_saga_cutover ADD COLUMN timer_dependency_evidence jsonb,
    ADD CONSTRAINT ns_serial_saga_timer_dependency_evidence_check CHECK (
        timer_dependency_evidence IS NULL OR
        (phase = 'ACTIVE' AND jsonb_typeof(timer_dependency_evidence) = 'array' AND
            jsonb_array_length(timer_dependency_evidence) BETWEEN 1 AND 16)
    );
