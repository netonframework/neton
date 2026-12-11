ALTER TABLE nd_async_result_outbox ADD COLUMN recovery_audit jsonb,
    ADD CONSTRAINT nd_async_result_recovery_audit_check CHECK (
        recovery_audit IS NULL OR (state='CONFIRMED' AND jsonb_typeof(recovery_audit)='object')
    );
