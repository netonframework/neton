ALTER TABLE ns_serial_saga ADD COLUMN trace_id text, ADD COLUMN start_span_id text,
    ADD CHECK ((trace_id IS NULL) = (start_span_id IS NULL)),
    ADD CHECK (trace_id IS NULL OR (trace_id ~ '^[0-9a-f]{32}$' AND trace_id <> repeat('0',32)
        AND start_span_id ~ '^[0-9a-f]{16}$' AND start_span_id <> repeat('0',16)));
