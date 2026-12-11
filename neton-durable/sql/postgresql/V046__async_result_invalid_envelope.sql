ALTER TABLE nd_async_result_outbox
    DROP CONSTRAINT nd_async_result_outbox_last_failure_check,
    ADD CONSTRAINT nd_async_result_outbox_failure_kind
        CHECK (last_failure IN ('UNCONFIRMED', 'ATTEMPTS_EXHAUSTED', 'DEADLINE_ELAPSED', 'INVALID_ENVELOPE'));
