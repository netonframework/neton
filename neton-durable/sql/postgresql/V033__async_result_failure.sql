ALTER TABLE nd_async_result_outbox ADD COLUMN last_failure text
    CHECK (last_failure IN ('UNCONFIRMED', 'ATTEMPTS_EXHAUSTED', 'DEADLINE_ELAPSED'));
