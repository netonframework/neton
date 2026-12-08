ALTER TABLE nd_result_target ADD COLUMN command_trace_id text, ADD COLUMN command_parent_span_id text,
    ADD CONSTRAINT nd_command_trace_pair CHECK (
        (command_trace_id IS NULL AND command_parent_span_id IS NULL) OR
        (query_wire IS NOT NULL AND command_trace_id IS NOT NULL AND command_parent_span_id IS NOT NULL
            AND command_trace_id ~ '^[0-9a-f]{32}$' AND command_trace_id <> repeat('0',32)
            AND command_parent_span_id ~ '^[0-9a-f]{16}$' AND command_parent_span_id <> repeat('0',16))
    );
