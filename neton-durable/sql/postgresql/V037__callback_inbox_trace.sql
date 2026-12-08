ALTER TABLE nd_async_inbox ADD COLUMN receiver_trace_id text, ADD COLUMN receiver_parent_span_id text,
    ADD CONSTRAINT nd_callback_inbox_trace_pair CHECK (
        (receiver_trace_id IS NULL AND receiver_parent_span_id IS NULL) OR
        (canonical_message_id IS NULL AND receiver_trace_id IS NOT NULL AND receiver_parent_span_id IS NOT NULL
            AND receiver_trace_id ~ '^[0-9a-f]{32}$' AND receiver_trace_id <> repeat('0',32)
            AND receiver_parent_span_id ~ '^[0-9a-f]{16}$' AND receiver_parent_span_id <> repeat('0',16))
    );
