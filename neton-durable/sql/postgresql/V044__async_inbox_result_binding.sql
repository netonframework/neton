ALTER TABLE nd_async_inbox
    ADD COLUMN result_operation_id uuid,
    ADD COLUMN result_send_until bigint,
    ADD CONSTRAINT nd_async_inbox_result_binding CHECK (
        (result_operation_id IS NULL AND result_send_until IS NULL) OR
        (canonical_message_id IS NULL AND result_operation_id IS NOT NULL AND result_send_until IS NOT NULL
            AND result_send_until BETWEEN accept_until AND 253402300799)
    );
