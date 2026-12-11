ALTER TABLE ns_serial_saga_cutover ADD COLUMN dependency_evidence jsonb,
    ADD CONSTRAINT ns_serial_saga_dependency_evidence_check CHECK (
        dependency_evidence IS NULL OR
        (phase = 'ACTIVE' AND jsonb_typeof(dependency_evidence) = 'array' AND
            jsonb_array_length(dependency_evidence) BETWEEN 1 AND 16)
    );
