-- Optional correlation only; existing queued work has no submission trace.
ALTER TABLE nd_outbox ADD COLUMN delivery_trace_id text, ADD COLUMN delivery_parent_span_id text,
    ADD CHECK (
        (delivery_trace_id IS NULL AND delivery_parent_span_id IS NULL) OR
        (delivery_trace_id IS NOT NULL AND delivery_parent_span_id IS NOT NULL AND
         octet_length(delivery_trace_id) = 32 AND delivery_trace_id ~ '^[0-9a-f]{32}$'
         AND delivery_trace_id <> repeat('0', 32) AND
         octet_length(delivery_parent_span_id) = 16 AND delivery_parent_span_id ~ '^[0-9a-f]{16}$'
         AND delivery_parent_span_id <> repeat('0', 16))
    );
